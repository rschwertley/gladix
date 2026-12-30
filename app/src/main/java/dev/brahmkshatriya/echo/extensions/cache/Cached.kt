package dev.brahmkshatriya.echo.extensions.cache

import com.mayakapps.kache.FileKache
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.clients.AlbumClient
import dev.brahmkshatriya.echo.common.clients.ArtistClient
import dev.brahmkshatriya.echo.common.clients.FollowClient
import dev.brahmkshatriya.echo.common.clients.HideClient
import dev.brahmkshatriya.echo.common.clients.LikeClient
import dev.brahmkshatriya.echo.common.clients.LyricsClient
import dev.brahmkshatriya.echo.common.clients.LyricsSearchClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.clients.SaveClient
import dev.brahmkshatriya.echo.common.clients.ShareClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.helpers.MediaUnavailableException
import dev.brahmkshatriya.echo.common.helpers.Page
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.ImageHolder
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.NetworkConnection
import dev.brahmkshatriya.echo.common.providers.MusicExtensionsProvider
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Tab
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.exceptions.WrongItemException
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.EXTENSION_ID
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.playback.listener.RadioFallback
import dev.brahmkshatriya.echo.ui.feed.GLADIX_FOLDER
import dev.brahmkshatriya.echo.ui.feed.folderAlbum
import dev.brahmkshatriya.echo.ui.feed.hasTracksOnTap
import dev.brahmkshatriya.echo.ui.feed.isExtParamLoad
import dev.brahmkshatriya.echo.ui.feed.loadFolderFeed
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getAs
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getIf
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.isClient
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.extensions.exceptions.AppException.Companion.toAppExceptionChecked
import dev.brahmkshatriya.echo.history.db.toSlim
import dev.brahmkshatriya.echo.utils.CacheUtils
import dev.brahmkshatriya.echo.utils.CacheUtils.getFromCache
import dev.brahmkshatriya.echo.utils.CacheUtils.saveToCache
import dev.brahmkshatriya.echo.utils.Serializer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import dev.brahmkshatriya.echo.utils.BoundedLoadAll.loadAllBounded
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass

// [2026-11-07] Cached.storedMarks on disk: one file per extension, the dead-song marks last returned for its songs, by track
// id. Playable.No only (its reason), with when a list last showed it. Defaulted, per CachedPlaylistTracks' note.
@Serializable
data class StoredMarks(val marks: Map<String, StoredMark> = emptyMap())

@Serializable
data class StoredMark(val reason: String, val seenAt: Long = 0L)

/**
 * ⚠⚠ NEW FIELDS MUST BE DEFAULTED, BECAUSE OLD ENTRIES ON DISK MUST STILL DECODE.
 * These files live in filesDir and survive an upgrade, a force-close and Android's Clear cache
 * (see CacheUtils.cacheDir), so there is always a population written by the previous build.
 * A default means an old entry decodes with writtenByUsAtMs = null, which reads as "not ours" and
 * simply takes the normal revalidation path - no migration, no version field, nothing to fail.
 * ⚠⚠ [AMENDED 2026-10-15] THE LAST CLAUSE NO LONGER HOLDS - THERE IS NOW A VERSION
 * FIELD, and it exists because a default could not express the change that needed expressing. A
 * default handles a NEW field whose absence is meaningful ("not ours"); it cannot handle an entry
 * whose EXISTING fields were written wrong. [CachedPlaylistTracks.schema] is for the second case.
 * ⚠️ writtenByUsAtMs IS THE POST-SAVE TRUST WINDOW. Set only by
 * [Cached.writePlaylistTracksCache], i.e. only when WE committed an edit and know the resulting
 * order. For TRUST_WINDOW_MS afterwards a revalidation may not replace the list, so a read endpoint
 * that lags the write it just acknowledged cannot put the user's pre-edit order back on screen.
 */
@Serializable
data class CachedPlaylistTracks(
    val savedAtMs: Long,
    val tracks: List<Track>,
    val writtenByUsAtMs: Long? = null,
    /**
     * Entry format version, compared against [Cached.TRACKS_SCHEMA] on every read.
     *
     * ⚠⚠ 0 MEANS "WRITTEN BEFORE 2026-10-15" AND MUST BE REJECTED. Schema-0 entries
     * were written through an extras ALLOWLIST that kept only "NEXT" and "playlist_id"
     * ("album_id" for albums), so every track in them lost UnifiedExtension's `extension_id` - and
     * a Unified track without it cannot be routed at all: UnifiedExtension.loadTrack throws
     * ExtensionNotFoundException(null), "Media item has no extension stamp". These files live in
     * filesDir and survive Clear cache, so they cannot be waited out - the FIRST cold start after
     * the upgrade has to refuse them.
     * ⚠️ REJECTED, NOT DELETED. An entry nobody reads never refreshes its lastModified,
     * so CacheUtils.saveToCache's oldest-first eviction reclaims schema-0 files as new ones arrive.
     * No migration pass, and nothing to get wrong on a path that runs before playback.
     * [CORRECTED 2026-11-07] Rejecting schema 0 fixed the slim dropping `extension_id`, and that was not the whole
     * cause. The stores were also SHARED ACROSS EXTENSIONS by id: a list opened in Deezer wrote rows with no stamp
     * (Deezer stamps nothing; only Unified's withExtensionId does), and the same list opened in Unified read them and
     * played every row unstamped, until [extensionId]. Crashlytics 3b4ebfb6 on 1156; reproduced on device on 1171.
     */
    val schema: Int = 0,
    /**
     * The extension that wrote this entry (2026-11-07). Read only by the same extension: see Cached.readTracksEntry.
     * NULL (written before this field) IS ACCEPTED BY EVERY READER BUT UNIFIED, by decision: rejecting it everywhere
     * sent each list's first Play or Shuffle back to the live load (~3.8 s on a 1,810-song playlist, 1167) and left a
     * list not reopened online unable to paint offline. Unified is the only reader that routes by the rows' stamps, so
     * only it is refused them. A non-Unified reader of an entry Unified wrote gets rows stamped with that same extension
     * (Unified keeps the sub-extension's ids), and no non-Unified path routes by the stamp. The next write sets the id.
     */
    val extensionId: String? = null,
)

object Cached {
    class NotFound(id: String) : Exception("Cache not found for $id")

    private const val DURABLE_PLAYLIST_FOLDER = "playlist-tracks"
    // The memo and the durable store are keyed DIFFERENTLY on purpose (canonical vs raw id, see the
    // note at the coalescedTracks call below), so the prefixes are named once here rather than
    // spelled out at each of the five sites that touch them.
    private const val MEMO_PLAYLIST_PREFIX = "playlist:"
    // SEPARATE FOLDER, not a shared one with a prefixed key. Both stores key on "<id>-tracks", and an album
    // id and a playlist id are different namespaces that can collide on the same string - Deezer numbers
    // both. A shared folder would therefore need the key itself to carry the type, which would invalidate
    // every existing playlist entry for no gain. Two folders cost nothing and cannot collide.
    private const val DURABLE_ALBUM_FOLDER = "album-tracks"
    private const val MEMO_ALBUM_PREFIX = "album:"
    // The marks pass's memo entry (see launchMarksPass) - its own key, so it never joins or replaces the rows'.
    private const val MEMO_MARKS_PREFIX = "marks:"

    // [2026-11-07] The 5-minute copy of a list's rows, per extension: the rows carry that extension's stamps (or none),
    // which another extension cannot route - see CachedPlaylistTracks.extensionId. The marks pass's entry is not
    // keyed this way: it is read only for its verdicts, which are keyed by list id and shared on purpose (knownMarks).
    // [CORRECTED 2026-11-07] knownMarks is gone; the verdicts now go to storedMarks, by track id under the extension that ran
    // the pass. A list opened in two extensions inside 5 minutes can therefore record one's rows under the other's id;
    // inferred harmless (a mark only applies to a row with the same track id), and left as it is.
    private fun memoKey(prefix: String, extensionId: String, id: String) = "$prefix$extensionId:${canonicalId(id)}"

    // A list without its extension: the bust's re-check request (recheckLists), consumed by whichever fetch comes first.
    private fun listKey(prefix: String, id: String) = prefix + canonicalId(id)
    // DeezerPlaylistClient's two availability extras, by literal: app code cannot see that module (the same
    // reason HistoryEntity names FALLBACK_ID by literal). Keep the strings in step with it.
    // On a row: its dead-song check is still running. On the Playlist handed to loadTracks: the marks pass.
    private const val AVAILABILITY_PENDING_EXTRA = "gladix_availability_pending"
    private const val AVAILABILITY_AWAIT_EXTRA = "gladix_availability_await"
    // On the item handed to loadTracks after a cache bust: forget this list's verdicts and check again.
    private const val AVAILABILITY_RECHECK_EXTRA = "gladix_availability_recheck"
    // [2026-12-28] On the song handed to searchTrackLyrics when the user pressed Refresh (DeezerLyricsClient.LYRICS_REFRESH_EXTRA).
    private const val LYRICS_REFRESH_EXTRA = "gladix_lyrics_refresh"
    // Shared by both stores: the reasoning is identical (people reopen the same lists across days, and the
    // things that change underneath - a playlist edited elsewhere, an album's catalog metadata - change far
    // more slowly than that). Every in-app mutation busts its own entry, so this bounds only EXTERNAL edits.
    // ⚠⚠ 24h STILL APPLIES TO ALBUMS, AND NO LONGER TO PLAYLISTS. The Aug 3 decision
    // was one TTL for both; it was revisited on 2026-10-15 because a playlist is MUTABLE and an album
    // is not. A user who reorders a playlist and sees the old order for the rest of the day is a bug
    // report (and was one); an album's track list cannot change from inside this app at all, so the
    // short-circuit there is pure win and stays. Playlists now paint from the store and revalidate -
    // see [loadPlaylistTracksCached].
    // [CORRECTED 2026-12-25] "An album's track list cannot change" does not hold for PODCASTS, which are albums here
    // (Album.Type.Show): new episodes arrive and resume positions move. They reload on every open, see [loadAlbumTracksCached].
    private const val TRACKS_TTL_MS = 24L * 60 * 60 * 1000  // 24h, ALBUMS ONLY, NOT PODCASTS

    /** How long after our own save a revalidation may refresh nothing. See [CachedPlaylistTracks]. */
    private const val TRUST_WINDOW_MS = 90L * 1000

    // ══ DURABLE-CACHE ELIGIBILITY ══
    // GENERAL RULE: an item that carries its own expiry in `extras` is NOT written to, or read from, a
    // durable store. It still gets the in-flight dedup and the 5-minute memory layer, which are bounded by
    // the session; only the 24h on-disk entry is refused.
    //
    // The rule is about the EXPIRY, not about any particular kind of item. TRACKS_TTL_MS is our own 24h
    // guess at how fast a list changes underneath us, and it is a good guess for a user-built playlist. An
    // item that ships an expiry has told us the answer directly, and it is not our number: whatever the
    // source says, it supersedes the guess. Caching such an item durably would serve a list the SOURCE has
    // already declared dead, for up to a day, with pull-to-refresh as the only escape — the same failure
    // shape the prefetch asymmetry above exists to prevent.
    //
    // Written as a rule rather than a type check so any future item type that carries an expiry is covered
    // the day it lands, with no edit here. The first producer is Deezer's smarttracklist (the "Made for
    // you" daily mixes, which regenerate ~05:00 and set `expires` from EXPIRATION_DATE — see
    // DeezerParser.toSmartTracklist), but nothing below knows or cares about that.
    //
    // The VALUE is deliberately not parsed. Any format an extension chooses would have to be understood
    // here, and a parse failure would silently fall back to caching — the exact outcome the rule exists to
    // prevent. Presence of the key is the whole contract; "expires" is the reserved name.
    // ⚠⚠ CLOSED 2026-09-12: A SMARTTRACKLIST ID IS A SLOT, NOT A SNAPSHOT - CLOSED ON
    // EVIDENCE PLUS THIS MITIGATION, NOT ON CERTAINTY. The open question was whether `inspired-by-1`
    // names a STABLE DAILY SLOT that Deezer refills, or a SNAPSHOT of one day's generated mix. It decides
    // whether such an id can ever be a durable cache key.
    // THE EVIDENCE, from the STL-ID capture and GetMadeForMe:
    //   - `inspired-by-1` appears as BOTH the smarttracklist id AND the configuration id
    //     (stl=inspired-by-1 configId=inspired-by-1), alongside a SEPARATE compound dataId
    //     `6563868601.3949.1.1125.2179.20260829` that embeds a date. Slot plus instance, carried in two
    //     different fields - which is what a slot model looks like and not what a snapshot model does.
    //   - GetMadeForMe returned `inspired-by-1` through `inspired-by-5` plus `new-releases`: stable,
    //     enumerable, human-readable names. Snapshot ids do not come in a tidy numbered series.
    //   - AND THE LABEL ROTATES UNDER A FIXED ID, which is the same finding from the other side and was
    //     observed independently: module 46b377f1 read "Summer in slow-mo" and later "Hello, sunshine".
    //     A snapshot id would have changed WITH the content; this one outlived an editorial relabel.
    //     (Carried over from DeezerHomeFeedClient.probeSmartTracklist, now deleted - it asserted the slot
    //     model from this observation alone, and the captures above upgrade it from assertion to evidence.)
    // ⚠️ WHY THIS IS SAFE TO CLOSE WITHOUT BEING CERTAIN: THE CONSEQUENCE IS ALREADY MITIGATED
    // EITHER WAY, by the rule immediately below. These items ship `expires` and regenerate daily, so
    // carriesExpiry() already refuses to cache them durably - under BOTH readings. The id's form changes
    // no behaviour today, which is precisely why it does not need to be settled beyond this.
    // ⚠⚠ THIS REOPENS IF ANYTHING EVER CACHES SMARTTRACKLIST CONTENTS DURABLY. The moment the
    // expiry rule below stops covering them - a new cache path that does not consult carriesExpiry, an
    // extension that stops setting `expires`, or a deliberate exception - the slot-vs-snapshot question
    // becomes load-bearing again and the evidence above is suggestive rather than sufficient. Re-open it
    // BEFORE writing such a path, not after.
    private const val EXPIRES_EXTRA = "expires"
    private fun EchoMediaItem.carriesExpiry() = extras.containsKey(EXPIRES_EXTRA)

    /**
     * ⚠⚠ ALL EXTRAS ARE KEPT EXCEPT THE TOKEN, AND THE ALLOWLIST THAT USED TO BE HERE
     * SHIPPED A TOTAL PLAYBACK FAILURE. It kept exactly "NEXT" and "playlist_id" ("album_id" for
     * albums) - the keys DeezerUtil.log reads - and dropped everything else, including
     * UnifiedExtension's `extension_id`. Every Unified track served from this store was therefore
     * unroutable: `extras={}` in the log, ExtensionNotFoundException(null) from
     * UnifiedExtension.loadTrack, a 25-track queue skipped in under half a second. Introduced
     * d221f4c2 (2026-08-02); the 2026-10-15 paint-at-any-age change turned it from "broken for 24h
     * after each open" into permanent, which is when it became reportable.
     * ⚠️ AN ALLOWLIST CANNOT BE MADE CORRECT HERE, which is why the fix is not "add two
     * more keys". `extras` is populated by extensions, including third-party ones this repo cannot
     * read - the YouTube Music and Spotify contracts are unknown here - so any allowlist is a bet
     * that nobody needs a key we did not think of. Keeping everything removes the bet. NOW KEPT and
     * previously destroyed: `extension_id` and `cached` (UnifiedExtension routing), GAIN (loudness),
     * FALLBACK_ID and FILESIZE_MP3_MISC (Deezer's fallback and quality-ladder choice), plus every
     * third-party key we cannot enumerate.
     * [2026-11-11] GAIN is still kept but no longer read: loudness normalization was removed (AudioEffectsProcessor's
     * removal note). Deezer still writes it.
     *
     * ⚠⚠ TRACK_TOKEN IS THE ONE EXCLUSION, AND IT IS AN EXPIRY DECISION RATHER THAN A
     * SIZE ONE. Since paint-at-any-age these entries never expire, so a stored token can be WEEKS
     * old - and a stale token is a failure mode with history: it broke queue restore on 2026-05-11,
     * and since 1115 a token error can STEP DOWN THE QUALITY LADDER
     * (DeezerTrackClient.createStreamableForQuality's "Track token has no sufficient rights" branch)
     * instead of refreshing, so the user silently gets a lower bitrate. Omitting it instead routes
     * Deezer into the loadTrack self-heal it has taken for every cached track since 2026-08-02 -
     * proven in the field by ten weeks of working Deezer playback, which is exactly why this whole
     * defect stayed invisible.
     * ⚠️ THE SELF-HEAL'S COST IS ACCEPTED, NOT OVERLOOKED: one api.track per track per
     * cached open (the gate at DeezerTrackClient.loadTrack fires on an EMPTY token), and it
     * re-fetches by TOP-LEVEL id, which overwrites grafted art - see the note at MediaItemUtils'
     * size block. That is a known, bounded cost on a path that demonstrably works.
     * ⚠️ REVISIT KEEPING THE TOKEN ONLY AFTER TRACING A STALE ONE END TO END ON DEVICE -
     * i.e. establishing which branch a weeks-old token actually reaches at stream time, the
     * refresh branch or the step-down one. It cannot be settled by reading: both branches match on
     * server-supplied strings. Do not re-add it as an optimisation.
     *
     * ⚠️ WHAT KEEPING THE REST COSTS, MEASURED RATHER THAN GUESSED: the 2026-09 capture at
     * MediaItemUtils' size note puts extras at 0.9 KB of a 6.0 KB item (in-memory chars x2, so
     * roughly half that as UTF-8 JSON on disk), and TRACK_TOKEN dominated that figure - so dropping
     * it takes most of the increase back. The folder cap is 50 MB with oldest-first eviction
     * (CacheUtils.CACHE_FOLDER_SIZE), which at ~1.7-2 KB per track is well over a thousand
     * twenty-five-track entries either way. The bound was never the thing at risk; `streamables` is
     * the heavy field and toSlim still drops it.
     *
     * ONE FUNCTION, NOT TWO: the old pair differed only in which context key it allowlisted, so the
     * note claiming the two forms "cannot be merged" expired with the allowlist itself.
     */
    // ⚠⚠ [2026-11-02] NO VERDICT IN THE STORE: isPlayable is written as Yes ("no opinion") and the pending
    // marker is dropped. The Oct 25 rule (a persisted verdict must not outlive a list reload) was applied to the
    // saved queue and History but not here, and the page paints this store at any age while the background
    // refresh only swaps it on an id change (revalidatePlaylistTracks) - so a dimmed row stayed dimmed across
    // reloads. Marks now come only from this session's check, through launchMarksPass.
    // [CORRECTED 2026-11-07] The store still holds no verdict, but marks are no longer this session's only: the app's copy
    // of the extension's verdicts is on disk by track id (storedMarks) and is applied when rows are painted from here
    // (withStoredMarks), so the Oct 25 rule no longer holds for these verdicts. A row here stays Yes so that copy, which
    // the extension re-checks daily, is the one place a verdict lives.
    private fun Track.toTracksCacheSlim(): Track =
        toSlim().copy(
            extras = extras - "TRACK_TOKEN" - AVAILABILITY_PENDING_EXTRA,
            isPlayable = Track.Playable.Yes,
        )

    /**
     * Bump when the stored shape changes meaning; see [CachedPlaylistTracks.schema].
     * internal rather than private so that field's KDoc link resolves.
     */
    internal const val TRACKS_SCHEMA = 1

    /**
     * The ONLY read of either tracks store. ⚠️ EVERY CALLER GOES THROUGH HERE so the
     * schema check cannot be forgotten at one of the four sites - which is the whole reason this is a
     * function and not an inline `?.takeIf` repeated four times.
     * [2026-11-07] And so the extension check cannot be: only [extensionId]'s own entry is returned (see
     * CachedPlaylistTracks.extensionId). One file per list still, so a list used under two extensions is
     * overwritten by whichever wrote last, and the other's next open fetches cold.
     */
    private fun readTracksEntry(
        app: App, itemId: String, folder: String, extensionId: String,
    ): CachedPlaylistTracks? =
        app.context.getFromCache<CachedPlaylistTracks>("$itemId-tracks", folder, durable = true)
            ?.takeIf {
                it.schema == TRACKS_SCHEMA &&
                    (it.extensionId == extensionId || it.extensionId == null && extensionId != UnifiedExtension.UNIFIED_ID)
            }

    // Invalidate the durable playlist-tracks entry so the next loadTracks re-fetches (via the canonical
    // re-resolve path) instead of short-circuiting within TTL. Wired to pull-to-refresh + edit "reload".
    fun bustPlaylistTracksCache(app: App, playlistId: String) =
        bustTracksCache(app, playlistId, DURABLE_PLAYLIST_FOLDER, MEMO_PLAYLIST_PREFIX)

    // Albums have no in-app mutation path (you cannot edit an album's track list), so unlike the playlist
    // one this exists for a single caller: pull-to-refresh. Without it, refreshTracks() would bust nothing
    // on an album page and the gesture would silently do nothing for 24h - the same failure the playlist
    // store had until the mutation sites were wired up.
    fun bustAlbumTracksCache(app: App, albumId: String) =
        bustTracksCache(app, albumId, DURABLE_ALBUM_FOLDER, MEMO_ALBUM_PREFIX)

    // ⚠⚠ BOTH LAYERS, AND THE MEMO IS THE ONE THAT MADE THE BUST A NO-OP. Deleting
    // only the file left [coalescedTracks]' 5-minute entry holding the PRE-EDIT list, so the very
    // next load returned it with no fetch at all - and then [loadPlaylistTracksCached] wrote that
    // stale list back with a fresh timestamp, RENEWING the 24h lease instead of clearing it. A
    // reporter saw the old order survive a save, repeated refreshes, a force-close and a Clear cache
    // (the durable store is in filesDir by design - see CacheUtils.cacheDir - so Clear cache cannot
    // touch it), until the memo finally aged out. Clearing the memo here is what makes
    // pull-to-refresh and the editor's "reload" actually reach Deezer.
    private fun bustTracksCache(app: App, id: String, folder: String, memoPrefix: String) {
        runCatching {
            val dir = CacheUtils.cacheDir(app.context, folder, durable = true)
            File(dir, "$id-tracks".hashCode().toString()).delete()
        }
        // canonicalId, because that is what the memo is keyed on - see the note at the
        // coalescedTracks call in loadPlaylistTracksCached. A raw-id removal would silently miss for
        // any extension that canonicalizes (YouTube Music's "VL" prefix).
        // [2026-11-07] Every extension's copy (memoKey): an edit or a refresh is about the list, whoever loaded it.
        val suffix = ":" + canonicalId(id)
        inFlightTracks.keys.removeIf { it.startsWith(memoPrefix) && it.endsWith(suffix) }
        // The marks pass's entry too (2026-11-02): it holds the pre-edit rows, and would re-emit their marks
        // without checking any song the edit added.
        inFlightTracks.remove(MEMO_MARKS_PREFIX + canonicalId(id))
        // And the extension's verdicts for this list (2026-11-02): the next fetch carries AVAILABILITY_RECHECK_EXTRA,
        // so Deezer forgets those rows' 30-minute verdicts and checks them again - a verdict must not outlive a
        // reload (Oct 25). Consumed by that fetch (recheckRequested).
        // [CORRECTED 2026-11-07] For these verdicts the Oct 25 rule is replaced: Deezer keeps them on disk and re-asks every
        // row of the list whatever its age; an answer replaces each verdict, a failed one leaves it. The daily re-check
        // (DeezerApi.dueIds) is what keeps a stored one honest. Why: see DeezerApi's availability note (1172/1173).
        recheckLists += listKey(memoPrefix, id)
        // The same rule for the app's copy of them (2026-11-04); see storedMarks.
        // [CORRECTED 2026-11-07] The verdicts are no longer forgotten on a reload: the extension keeps them and re-checks the
        // list (DeezerApi.markForRecheck), and the app's copy (storedMarks) is rewritten by that answer, not cleared here.
    }

    private val recheckLists: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // True once after a bust of [key]'s list - the fetch that asks for it passes AVAILABILITY_RECHECK_EXTRA.
    private fun recheckRequested(key: String) = recheckLists.remove(key)

    /**
     * Write a KNOWN-GOOD track list straight into both layers, bypassing any fetch.
     *
     * ⚠⚠ THE ONLY CALLER IS A SUCCESSFUL PLAYLIST SAVE, AND THAT IS THE POINT. The
     * editor already knows the exact new order (it maintains the list across the action loop and it
     * is what it sent to the extension), so after the server has accepted the edit there is no reason
     * to ask anyone what the playlist now looks like - least of all a read endpoint that may lag the
     * write it just acknowledged. Painting from this is both faster and more correct than a refetch.
     * ⚠️ BOTH LAYERS, OR IT DOES NOTHING. The durable entry is what the page paints from
     * on open ([getTracks] reads it age-agnostically); the memo is what [loadPlaylistTracksCached]
     * consults before fetching. Writing one and not the other just moves which layer serves the
     * stale copy.
     * ⚠️ SLIM ON DISK, FULL IN MEMORY, deliberately: the durable store has only ever
     * held [toTracksCacheSlim] forms (the 50 MB cap and the build-1008/1013 fat-Track OOMs are why),
     * while the memo feeds the live feed and playback and therefore needs the real tracks - which
     * includes the TRACK_TOKEN that the disk form deliberately drops.
     * ⚠️ RESPECTS carriesExpiry FOR THE DISK WRITE, same rule as every other writer
     * here: an item carrying its own expiry is never stored durably. The memo is still seeded, since
     * it is bounded by MEMORY_TTL_MS anyway.
     */
    // [2026-11-07] extensionId: the editor's, so the edit lands in the copy of the extension it was made under.
    fun writePlaylistTracksCache(app: App, extensionId: String, playlist: Playlist, tracks: List<Track>) {
        runCatching {
            if (!playlist.carriesExpiry()) app.context.saveToCache(
                "${playlist.id}-tracks",
                CachedPlaylistTracks(
                    savedAtMs = System.currentTimeMillis(),
                    tracks = tracks.map { it.toTracksCacheSlim() },
                    // The trust window: for TRUST_WINDOW_MS a revalidation may not replace this.
                    writtenByUsAtMs = System.currentTimeMillis(),
                    schema = TRACKS_SCHEMA,
                    extensionId = extensionId,
                ),
                DURABLE_PLAYLIST_FOLDER, durable = true
            )
            val key = memoKey(MEMO_PLAYLIST_PREFIX, extensionId, playlist.id)
            val now = System.currentTimeMillis()
            inFlightTracks[key] = now to CompletableDeferred(tracks)
            dropWhenExpired(app, key, now)
        }
    }

    // ⚠⚠ THE withContext IS THE FIX FOR A MAIN-THREAD ANR, NOT TIDINESS. This is a file read
    // PLUS a JSON decode, and being `suspend` imposes no dispatcher of its own - it ran on whatever
    // thread the caller was on. A cached Page<Shelf> decoded on main ANR'd a budget device (build
    // 1062). Wrapped HERE rather than at the callers because every cache read funnels through this one
    // function - getMedia, getFeed's three reads, and getFeedShelf's recursion through Category /
    // Categories - so a per-caller fix leaves the rest exposed, which is exactly how the 979 closure
    // came back on 1062. PagedSource.load carries the paging-path half; see its note.
    // [2026-12-05] READ AS A STREAM, not readText() then decode: a big entry (a 10,000-song liked list, saved by savingFeed) became
    // one String the size of the file before decoding began. Crashlytics db925213 (1194, 192 MB TV) was an ANR waiting for GC.
    // A failure is still a DecodingException; it carries a label instead of the file's text, which was never read into memory.
    @OptIn(ExperimentalSerializationApi::class)
    suspend inline fun <reified T> FileKache.getData(id: String) = runCatching {
        withContext(Dispatchers.IO) {
            val file = get(id) ?: throw NotFound(id)
            runCatching { File(file).inputStream().buffered().use { Serializer.json.decodeFromStream<T>(it) } }
                .getOrElse { throw Serializer.DecodingException("(cache entry $id, read as a stream)", it) }
        }
    }

    // Same hazard in the WRITE direction, same reasoning as getData above: toJson() encodes a whole
    // page and writeText hits the disk, on whatever thread called it. Fixed together because they are
    // one mechanism, not two.
    // [2026-12-05] WRITTEN AS A STREAM, not toJson() then writeText(): same reason as getData's note, in the write direction, where the
    // whole entry was built as one String (and grown by copying) on every save. A write that fails part-way leaves no half file:
    // read from kache 2.1.1's source (OkioFileKache.wrapCreationFunction), the block writes a temp file that is moved into place
    // only when it returns true, and is deleted on false or a throw.
    @OptIn(ExperimentalSerializationApi::class)
    suspend inline fun <reified T> FileKache.putData(id: String, data: T) = runCatching {
        withContext(Dispatchers.IO) {
            put(id) {
                runCatching {
                    File(it).outputStream().buffered().use { out -> Serializer.json.encodeToStream(data, out) }
                }.isSuccess
            }
        }
    }

    // ⚠️ PUBLIC INLINE: this body is COPIED into every caller's class file, not called. Changing anything
    // it touches - a member's visibility, its signature, its very existence - silently orphans every
    // caller that is not recompiled in the same run, and neither the compiler nor R8 will say a word. The
    // caller keeps its stale copy, links against the old member, and fails at RUNTIME with
    // NoSuchMethodError. Build 1058 shipped exactly that: `fileCache` went private here, Cached.kt was
    // recompiled, StreamableLoader was not, and every track resolve died calling App.getFileCache().
    // Callers today — NOTE THE SCOPE: this list is every site that inlines ANY of Cached's inline
    // functions, not just the one this comment heads, because the stale-inline hazard is per-CALLER, not
    // per-function. That is why it mixes them: StreamableLoader (loadMedia), MediaViewModel (getMedia and
    // loadMedia), TrackInfoViewModel (loadMedia), UnifiedExtension (getMedia), and the four *Fragment
    // feedData lambdas (getFeedShelf). Adding an inline function here adds its callers to this list.
    // Verified against the tree 2026-09-01.
    // If you edit this body, do a CLEAN build before shipping - app/build.gradle.kts's
    // verifyCleanKotlinOutput enforces that for release/nightly/stable, but it cannot help a local
    // install. `inline` is required here only for `reified T`; if that need ever goes away, drop the
    // keyword and this whole hazard with it.
    /**
     * ⚠⚠ THE ONE DEFINITION OF THE MEDIA-STATE CACHE KEY. It used to be
     * written out at both ends - the read in [getMedia] and the write in [loadMedia] - and a third
     * copy was about to appear in [setTrackLiked]. A key that is spelled in three places is a key
     * that can be spelled differently in one of them, and the failure would be silent: a write
     * nobody reads back.
     * ⚠️ extensionId IS THE ONE THE ITEM CARRIES, NOT A SUB-EXTENSION'S.
     * MediaItemUtils defines `MediaItem.extensionId` AS `state.extensionId`, and the playback read
     * resolves its Extension with getExtensionOrThrow(mediaItem.extensionId) - so the two sides are
     * literally the same string for a Unified/Combine item too (the container's id), and there is
     * no sub-extension variant to reconcile.
     * [2026-12-25] A RADIO HAS ITS OWN KEY. A song's radio usually has the song's id (Deezer, OpenGonic), so opening the radio's page
     * saved the radio over the song: its next play loaded it again, and offline it had nothing to play. Every other kind keeps the
     * old key, so nothing saved before this is lost. Radios saved under the old key are left there: see [getMedia].
     */
    fun mediaStateId(extensionId: String, itemId: String, kind: KClass<out EchoMediaItem>) =
        if (kind == Radio::class) "media-radio-$extensionId-$itemId-state"
        else "media-$extensionId-$itemId-state"

    /**
     * [2026-12-25] [kind] is the kind of item asked for; pass it when T is only EchoMediaItem. An entry holding another kind is a miss,
     * like no entry at all: a radio saved under a song's key before radios had their own, or an album with the same number as a
     * song. The id says nothing here, both have the same one.
     */
    suspend inline fun <reified T : EchoMediaItem> getMedia(
        app: App, extensionId: String, itemId: String, kind: KClass<out EchoMediaItem> = T::class,
    ) = runCatching {
        val fileCache = app.awaitFileCache()
        val id = mediaStateId(extensionId, itemId, kind)
        val saved = fileCache.getData<MediaState.Loaded<T>>(id).getOrThrow()
        if (saved.item::class != kind || holdsAnotherKind(fileCache, id, saved.item)) throw NotFound(id)
        saved
    }

    // [2026-12-25] Read as a Track, a saved radio comes out as a Track with the radio's title and no streams, so its class proves nothing.
    // An entry a media page saved also names its kind, which only a read as EchoMediaItem sees. One that playback saved names none,
    // and is always a song. A track with streams is a song for sure, so the second read is only for one without.
    @PublishedApi
    internal suspend fun holdsAnotherKind(cache: FileKache, id: String, read: EchoMediaItem): Boolean {
        if (read !is Track || read.streamables.isNotEmpty()) return false
        val named = cache.getData<MediaState.Loaded<EchoMediaItem>>(id).getOrNull()?.item ?: return false
        return named !is Track
    }

    /**
     * ⚠⚠ MAKES A LIKE SURVIVE THE NEXT REBUILD OF THE SAME TRACK. The player's
     * heart reads MediaItem.isLiked, i.e. the userRating on the timeline item's metadata, and
     * PlayerCallback.applyRating writes that - but the timeline item is REPLACED by
     * StreamableMediaSource with the one StreamableLoader built from a cached MediaState.Loaded
     * (MediaItemUtils.toMetaData derives userRating from its isLiked). So without this the next
     * separately-built MediaItem for a liked track - re-tapping it in a playlist, a second copy
     * further down the queue, a cold restore - came back with the PRE-LIKE heart, while the
     * overflow sheet beside it correctly offered "Unlike" from a fresh probe.
     * REPRODUCED ON DEVICE 2026-10-23 (Pixel 10, Deezer): liked from the player heart, re-tapped
     * the same track in the playlist, heart empty.
     *
     * ⚠️ READ-MODIFY-WRITE OF A STATE THAT IS ALREADY THERE, WHICH IS WHY IT
     * CANNOT POISON THE CACHE. It never calls loadItem and never invents an item, so the
     * wrong-item guard in [loadMedia] has nothing to guard here: the only thing written is the
     * state this just read back, under the key it was read from.
     * ⚠️ A MISS IS A NO-OP, DELIBERATELY. With no cached state there is nothing
     * stale to correct, and the next full load runs the isItemLiked probe for real - fabricating a
     * state here would also have to invent the other four capability fields.
     * ⚠️ MediaState.Loaded IS NOT A data class, so this spells out all nine
     * fields rather than using copy(). A field added there must be mirrored here, AND THE COMPILER
     * WILL NOT CATCH IT: these are named arguments, so a new field carrying a DEFAULT compiles
     * cleanly and is silently dropped from every state this rewrites. There is a matching note at
     * that constructor.
     * ⚠️ THE EXTENSION IS NOT CONSULTED. The caller has already told the
     * extension (LikeClient.likeItem succeeded); this only aligns our cache with it.
     */
    // [2026-12-05] [alsoSaved]: write isSaved = [liked] too, for an extension where the two are one question (Deezer's song heart and
    // library toggle are both Loved Tracks: DeezerExtension.isTrackLoved). Used by ExtensionLoader's onLikedChanged hook, so a like
    // made elsewhere does not leave the save button stale (the 2026-10-24 stale heart, through the save button).
    // [2026-12-05] Returns what it did, for ExtensionLoader's LIKED-SYNC line: "miss" (nothing cached, no write), "same" (already
    // so, no write), "hit" (rewritten), "write-failed". applyRating ignores it.
    suspend fun setTrackLiked(
        app: App, extensionId: String, trackId: String, liked: Boolean, alsoSaved: Boolean = false,
    ): String {
        return stateWrites.withLock {
            val cached = getMedia<Track>(app, extensionId, trackId).getOrNull() ?: return "miss"
            if (cached.isLiked == liked && (!alsoSaved || cached.isSaved == liked)) return "same"
            runCatching {
                app.awaitFileCache().putData(
                    mediaStateId(extensionId, trackId, Track::class),
                    MediaState.Loaded(
                        extensionId = cached.extensionId,
                        item = cached.item,
                        isFollowed = cached.isFollowed,
                        followers = cached.followers,
                        isSaved = if (alsoSaved) liked else cached.isSaved,
                        isLiked = liked,
                        isHidden = cached.isHidden,
                        showRadio = cached.showRadio,
                        showShare = cached.showShare,
                        // PRESERVED, NOT CLEARED. This learned ONE field from a successful like; the
                        // flag says some OTHER probe never answered, and that is still true. Clearing
                        // it here would stop the re-probe that would have filled the rest in.
                        probesDegraded = cached.probesDegraded,
                        coverCheckedAt = cached.coverCheckedAt,
                    )
                )
            }.fold({ "hit" }, { "write-failed" })
        }
    }

    /**
     * [2026-12-21] A REPLACED COVER REACHES THE PLAYER. A song's saved copy keeps the cover of its first load for ever (no TTL,
     * see [loadMedia]), so a cover changed since then showed in lists but not in the player, the queue or History. Now a song that
     * is playing has its details asked for again in the background, at most once per [COVER_RECHECK_MS], and a different cover
     * goes into the saved copy. The next load of that song serves it; the item already playing is left as it is.
     * Called by PlayerService (TrackingListener.onSongPlaying), a few seconds into the song, so it never holds up a start and a
     * run of skips asks nothing. Not a TTL on the read: [loadMedia] still serves the copy whatever its age.
     * From loadTrack and not from the list's item: an extension was found whose lists carry a smaller picture than loadTrack
     * gives, which would have turned every song blurry from its second play.
     * ⚠️ ASKED WITH NO COVER, ALBUM, ARTISTS, SERVERS OR STREAM TOKEN: with them an extension may answer from what it was given
     * and never ask its server. Everything in the answer but the cover is dropped, so no new stream token reaches the disk.
     * ⚠️ A DIFFERENT ALBUM IN THE ANSWER MEANS ANOTHER RELEASE, and its cover is not this song's: a liked song can be stored with
     * the art of the release that plays (DeezerLibraryClient.graftFavTrack), while its own id answers with the other one.
     * The check is stamped even when the ask fails, so a song is asked for once a week whatever the outcome. Not while offline.
     * [2026-12-21] Not for an extension that is given other music extensions (MusicExtensionsProvider): its loadTrack can search
     * and load on those too, which is too much to ask for a cover. Its songs keep the cover of their first load.
     * Only [Track.cover], and the background when it was the same picture; the album's own cover inside the track is left alone.
     */
    suspend fun refreshCover(app: App, extension: Extension<*>, trackId: String) {
        if (app.networkFlow.value == NetworkConnection.NotConnected) return
        val saved = getMedia<Track>(app, extension.id, trackId).getOrNull() ?: return
        if (System.currentTimeMillis() - saved.coverCheckedAt in 0 until COVER_RECHECK_MS) return
        if (extension.isClient<MusicExtensionsProvider>()) return
        val asked = saved.item.withoutStreamToken().copy(
            cover = null, background = null, album = null, artists = listOf(), streamables = listOf(),
        )
        val fresh = withTimeoutOrNull(COVER_ASK_TIMEOUT_MS) {
            loadItem(extension, asked).getOrElse { if (it is CancellationException) throw it else null }
        }
        val album = saved.item.album?.id
        val cover = fresh?.takeIf {
            canonicalId(it.id) == canonicalId(saved.item.id) && (album == null || (it.album?.id ?: album) == album)
        }?.cover
        stateWrites.withLock {
            // Read again: a like may have been written while the extension answered.
            val now = getMedia<Track>(app, extension.id, trackId).getOrNull() ?: return
            val old = now.item
            app.awaitFileCache().putData(
                mediaStateId(extension.id, trackId, Track::class),
                MediaState.Loaded(
                    extensionId = now.extensionId,
                    item = if (cover == null || cover == old.cover) old else old.copy(
                        cover = cover, background = if (old.background == old.cover) cover else old.background,
                    ),
                    isFollowed = now.isFollowed,
                    followers = now.followers,
                    isSaved = now.isSaved,
                    isLiked = now.isLiked,
                    isHidden = now.isHidden,
                    showRadio = now.showRadio,
                    showShare = now.showShare,
                    probesDegraded = now.probesDegraded,
                    coverCheckedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    private const val COVER_RECHECK_MS = 7L * 24 * 60 * 60 * 1000
    private const val COVER_ASK_TIMEOUT_MS = 30_000L

    // [2026-12-21] [setTrackLiked] and [refreshCover] both read an entry, change one thing and write it back.
    private val stateWrites = Mutex()

    // Normalize a media id before the round-trip equality check in loadMedia below. Some extensions return a
    // CANONICALIZED form of the id they were asked for; comparing normalized forms tolerates that without
    // weakening the wrong-item guard — two genuinely different ids still differ after normalizing, so
    // cache-poisoning protection is intact — and it is a NO-OP for ids that round-trip unchanged (e.g.
    // Deezer), so exact-match behaviour is preserved identically. Structured as "normalize then compare": add
    // the next known convention as another transform here, not as another guard.
    // Known conventions:
    //   - YouTube Music wraps a playlist id in a "VL" browse prefix: loadItem("VLPLaJ…") legitimately returns
    //     the same playlist with canonical id "PLaJ…". Strip a leading "VL".
    // @PublishedApi internal so the public inline loadMedia can reference it after inlining.
    @PublishedApi
    internal fun canonicalId(id: String) = id.removePrefix("VL")

    /**
     * A capability probe's result, degraded to null ("unknown") on failure and reported once.
     *
     * ⚠⚠ null ARRIVES TWO WAYS AND THEY MEAN THE SAME THING TO EVERY
     * CONSUMER: the item did not declare the capability (the Result itself is null, from
     * [loadMedia]'s `else null`), or the probe failed. Both are "we do not know", which is what
     * the nullable field on MediaState.Loaded is for.
     * ⚠️ CancellationException IS RETHROWN, NEVER DEGRADED.
     * ExtensionUtils.get wraps the call in runCatching, so a cancelled probe arrives here as a
     * Result.failure rather than unwinding - and swallowing it would detach this coroutine from
     * its parent's cancellation. Same guard, same reason, as the one in
     * ExtensionUtils.getOrThrow(throwableFlow).
     * ⚠️ @PublishedApi internal BECAUSE [loadMedia] IS PUBLIC INLINE. Read the
     * stale-inline hazard note above that function before changing this signature: a caller that
     * is not recompiled in the same run keeps its inlined copy and links against whatever was
     * here before.
     */
    @PublishedApi
    internal fun <T> Result<T?>?.probeOrNull(
        extensionId: String, probe: String, failed: MutableList<String>
    ): T? {
        val result = this ?: return null
        return result.getOrElse { throwable ->
            if (throwable is CancellationException) throw throwable
            failed.add(probe)
            CapabilityProbeFailure.record(extensionId, probe, throwable)
            null
        }
    }

    // Ids are EXTENSION-AUTHORED and unbounded, so cap them HERE rather than letting
    // PlayerEventListener's generic MAX_MSG_LEN absorb an arbitrary one — the same reasoning as
    // MAX_EXT_NAME_LEN capping extension names independently of the message budget. A Spotify local-file
    // URI is `spotify:local:{artist}:{album}:{title}:{duration}` fully percent-encoded, so Cyrillic runs
    // to six characters per letter and one id alone passes 300; two of them will not fit any budget worth
    // having.
    //
    // ELIDED FROM THE MIDDLE, NOT TRUNCATED FROM THE END, because the two failure shapes show up in
    // different places. A SUBSTITUTION (a different item entirely, e.g. a local file resolving to the
    // catalogue track it was matched against) is obvious from the head. An ENCODING or ROUND-TRIP
    // difference keeps the same head and differs only in the tail — end-truncation hides exactly that
    // case, which is the one worth catching. Keeping both ends distinguishes them at a glance.
    // 95 chars each, so two ids plus framing land near 240 and fit inside MAX_MSG_LEN.
    @PublishedApi
    internal fun idForMessage(id: String) =
        if (id.length <= 96) id else id.take(47) + "…" + id.takeLast(47)

    // ⚠️ PUBLIC INLINE: this body is COPIED into every caller's class file, not called. Changing anything
    // it touches - a member's visibility, its signature, its very existence - silently orphans every
    // caller that is not recompiled in the same run, and neither the compiler nor R8 will say a word. The
    // caller keeps its stale copy, links against the old member, and fails at RUNTIME with
    // NoSuchMethodError. Build 1058 shipped exactly that: `fileCache` went private here, Cached.kt was
    // recompiled, StreamableLoader was not, and every track resolve died calling App.getFileCache().
    // Callers today — NOTE THE SCOPE: this list is every site that inlines ANY of Cached's inline
    // functions, not just the one this comment heads, because the stale-inline hazard is per-CALLER, not
    // per-function. That is why it mixes them: StreamableLoader (loadMedia), MediaViewModel (getMedia and
    // loadMedia), TrackInfoViewModel (loadMedia), UnifiedExtension (getMedia), and the four *Fragment
    // feedData lambdas (getFeedShelf). Adding an inline function here adds its callers to this list.
    // Verified against the tree 2026-09-01.
    // If you edit this body, do a CLEAN build before shipping - app/build.gradle.kts's
    // verifyCleanKotlinOutput enforces that for release/nightly/stable, but it cannot help a local
    // install. `inline` is required here only for `reified T`; if that need ever goes away, drop the
    // keyword and this whole hazard with it.
    /**
     * @param preferCache serve a previously-cached [MediaState.Loaded] WITHOUT contacting the extension.
     *   Defaults to false. Passed true from StreamableLoader ONLY — the playback path — and deliberately
     *   NOT from MediaViewModel or TrackInfoViewModel, which open the media page where isSaved / isLiked /
     *   followers are exactly the values that must be fresh.
     *
     * ⚠️ THIS MAKES AN EXISTING BEHAVIOUR EXPLICIT RATHER THAN INTRODUCING ONE. Restored Unified tracks
     * already resolve from cache today — but only because UnifiedExtension.loadTrack throws on their
     * missing extension_id and the fallback below catches it. Once that stamp is restored
     * (ResumptionUtils.restamped) the throw stops, and without this flag every restored track would
     * attempt a network call first. Offline that means waiting out the sub-extension's timeouts (Deezer:
     * connect 15s + read 10s) INSIDE THE BUFFERING PATH, where it would meet the 5s buffering watchdog and
     * the 60s stuck detector, on a queue that is the reliable offline case today.
     *
     * ⚠️ STALENESS IS UNBOUNDED, AND THAT IS A CHOSEN POLICY, NOT AN OVERSIGHT. Do not add a TTL here
     * "as an obvious improvement": an age check reintroduces the network attempt for precisely the offline
     * case this exists to protect, which is the one thing it must never do.
     */
    suspend inline fun <reified T : EchoMediaItem> loadMedia(
        app: App, extension: Extension<*>, state: MediaState<T>, preferCache: Boolean = false,
    ) = coroutineScope {
        runCatching {
            // ⚠️ SAFE TO PLAY FROM, AND THIS IS THE REASON — it is not obvious and it is what makes the
            // whole flag sound: a cached MediaState.Loaded carries NO STREAM URL. Streams are resolved
            // separately at play time by loadStreamableMedia, so a stale cached state cannot produce an
            // expired or wrong playback URL. What it can hold stale is display/library metadata, which is
            // why this is confined to the playback path and kept away from the media-page callers.
            //
            // The five capability probes below (isSaved / isFollowed / followers / isLiked / isHidden) are
            // SKIPPED ENTIRELY on this path, not half-refreshed. None of them is displayed for a queue
            // item being resolved for playback, and skipping them is exactly what happens today via the
            // throw — half-refreshing would be new behaviour nobody asked for.
            // ⚠️ [CORRECTED 2026-10-23] "SKIPPED ENTIRELY ON THIS PATH" IS TRUE ONLY OF A
            // CACHE HIT. preferCache short-circuits only when getMedia RETURNS something; on a miss the
            // full load below runs with all five probes and writes the state, so a track's FIRST play
            // does probe isLiked and does populate the cache. That is what makes a stale like possible
            // at all - the first play stores isLiked, a later like updates the player and the extension
            // but not that entry - and why [setTrackLiked] exists.
            // ⚠⚠ A CACHED TRACK WITH NO SERVERS IS TREATED AS A MISS, BECAUSE SUCH A STATE WAS
            // WRITTEN AS A LEGITIMATE SUCCESS AND THEN SERVED FOREVER. An extension can return a track
            // with zero streamables WITHOUT THROWING - Spotify did exactly that while it was answering
            // 403s - and Combine passes that straight through (its loadTrack returns
            // `metaTrack.copy(streamables = allStreamables)`, and when the metadata extension is also the
            // preferred stream extension that list is metaTrack.streamables verbatim). So the write below
            // stored streamables=[] under media-echo_combine-<id>-state as a normal success, and the
            // no-TTL policy means it outlives the 403s, the Spotify fix, and the extension update.
            // ⚠️ WHAT IT LOOKED LIKE, MEASURED ON DEVICE 2026-10-10 (GladixPlayback capture): a 4 ms
            // "loadTrack result servers=[]" - too fast for any extension call, i.e. this line - then
            // selectServerIndex -1, then StreamableLoader.loadServer throwing TrackUnavailableException
            // ("No playable source for this track"), then StreamableMediaSource's null/empty-sources arm,
            // then a SILENT skip, because PlayerEventListener only emits once the breaker trips. The next
            // track in the same queue, on the same Combine -> Spotify route, got 2 servers and played -
            // which is what proves the route was healthy and only the remembered state was not.
            // ⚠⚠ THIS IS NOT THE TTL THE NOTE ABOVE FORBIDS, AND THE DIFFERENCE IS THE WHOLE POINT.
            // That note protects the OFFLINE restored queue, whose cached states carry REAL servers; this
            // test is `servers.isEmpty()`, so it fires only on states that are structurally incapable of
            // producing playback and never on the ones being protected. It asks "can this state possibly
            // play", never "how old is it" - no age check, no freshness, nothing to re-attempt for a state
            // that would have worked.
            // ⚠️ OFFLINE WITH A POISONED ENTRY IS UNCHANGED: loadItem fails fast (offline is a
            // DNS/connect failure, not a read timeout), and the getOrElse fallback below re-serves the same
            // empty state, ending in the same skip as before. That fallback is deliberately NOT given this
            // guard - doing so would surface the extension's error offline instead, which is a separate
            // decision about what an offline user sees.
            // ⚠️ IT SELF-HEALS AND NEEDS NO CACHE WIPE: the entry is bypassed on the next play and
            // then overwritten by the write below when the reload succeeds.
            // ⚠️ `as?` PLUS `== true` IS DELIBERATE: a non-Track state (album, artist, playlist) has no
            // servers to test, so the predicate must be FALSE for it and the cache still preferred. A
            // direct `!servers.isEmpty()` would make every non-Track cache read a miss.
            // ⚠⚠ A DEGRADED ENTRY IS ALSO A MISS, AND IT IS THE SAME KIND OF
            // TEST AS THE EMPTY-SERVERS ONE ABOVE - NOT THE TTL THE NOTE FORBIDS. It asks "did
            // this state ever find out?", which is a STRUCTURAL property written into the entry at
            // build time (MediaState.Loaded.probesDegraded), never "how old is it". A state whose
            // probes all answered is preferred forever, exactly as before.
            // ⚠️ WHY IT MATTERS ON THIS PATH SPECIFICALLY: a cache hit here
            // skips all five probes, so a single failed probe would otherwise be remembered as the
            // answer for the life of the entry - an unfilled heart on every later play of that
            // track, which is the stale-heart class [setTrackLiked] exists to prevent.
            // ⚠️ OFFLINE STILL PLAYS, AND THAT IS WHY THE ENTRY IS STILL
            // WRITTEN RATHER THAN SKIPPED. Bypassing the cache means loadItem runs and fails fast
            // offline (DNS/connect, not a read timeout), and the getOrElse fallback below re-serves
            // this very state - so the cost is one doomed attempt, not a track that cannot play.
            // NOT persisting a degraded load would have left nothing to fall back to at all.
            if (preferCache) getMedia<T>(app, extension.id, state.item.id, state.item::class).getOrNull()
                ?.takeUnless {
                    (it.item as? Track)?.servers?.isEmpty() == true || it.probesDegraded
                }
                ?.let { return@runCatching withCallerVerdict(state.item, it) }
            val result = runCatching {
                val new = loadItem(extension, state.item).getOrThrow()
                // Deleted/unavailable content: some extensions (e.g. Deezer) return a BLANK item (empty id)
                // instead of raising an error when the content no longer exists — a NORMAL condition, not a
                // bug. Surface a friendly, localized "no longer available" message (the header Error holder
                // renders it via getFinalTitle's `?: throwable.message` fallback) rather than the raw
                // wrong-item ISE below. Checked FIRST: a blank id can never legitimately match a real id, so
                // it would otherwise always fall into the mismatch branch. (Still routes through the cache
                // fallback below, so a previously-cached copy is preferred when one exists.)
                if (new.id.isBlank()) throw MediaUnavailableException(
                    app.context.getString(R.string.x_no_longer_available, state.item.title)
                )
                // Compare CANONICAL ids, not raw strings: an extension may legitimately return a canonicalized
                // form of the requested id (see canonicalId — YTM drops its "VL" playlist prefix), and raw
                // equality would false-positive this guard. A genuinely different item still mismatches. The
                // message keeps the RAW ids so a real mismatch stays diagnosable.
                // [2026-12-25] Ids only, and no type check needed: [loadItem] asks for the item's own kind (loadTrack for a Track, loadRadio
                // for a Radio), so the answer cannot be another kind. The mix-up was in the saved copy; [getMedia] checks that.
                // WrongItemException, not error(): an anonymous IllegalStateException cannot be told
                // apart from any other app-side throw, and the skip reports group on the class. See the
                // note on that type.
                if (canonicalId(new.id) != canonicalId(state.item.id)) throw WrongItemException(
                    "loadItem returned wrong item: expected ${idForMessage(state.item.id)}, " +
                        "got ${idForMessage(new.id)}"
                )
                // ⚠️ DECIDED 2026-10-31: THE PLAYBACK PATH KEEPS AWAITING THESE CHECKS ON A CACHE MISS. Evoe 658fc80d
                // (github.com/Doggo785/evoe, "start playback without waiting for likes") was reviewed and NOT taken:
                // skipping them and verifying after STATE_READY with replaceMediaItem touches the crossfade's
                // transition path, the same ground as Evoe 3b385d2a, declined on 2026-10-24; and a "bounded, unknown on
                // timeout" variant would show an empty heart on liked songs, which is the 2026-10-23 stale-heart bug.
                // Known cost: the first uncached play of a session can wait for Deezer's one liked-list fetch
                // (DeezerExtension.fetchLiked). A restored queue is unaffected - preferCache serves it from cache.
                // [2026-11-06] Still awaited. That fetch now starts at hydration (DeezerExtension.warmLiked), so a start waits only for
                // what is left of it. A failed fetch reaches these probes as a throw now, so it is "unknown" and re-probed.
                val isSaved = async {
                    if (new.isSaveable) extension.getIf<SaveClient, Boolean> {
                        isItemSaved(new)
                    } else null
                }
                val isFollowed = async {
                    if (new.isFollowable) extension.getIf<FollowClient, Boolean> {
                        isFollowing(new)
                    } else null
                }
                val followers = async {
                    if (new.isFollowable) extension.getIf<FollowClient, Long?> {
                        getFollowersCount(new)
                    } else null
                }
                val isLiked = async {
                    if (new.isLikeable) extension.getIf<LikeClient, Boolean> {
                        isItemLiked(new)
                    } else null
                }
                val isHidden = async {
                    if (new.isHideable) extension.getIf<HideClient, Boolean> {
                        isItemHidden(new)
                    } else null
                }
                // ⚠⚠ A FAILED CAPABILITY PROBE IS "UNKNOWN", NOT A FAILED LOAD.
                // These five were `.getOrThrow()`, so ANY of them failing failed the whole
                // MediaState.Loaded - and on a cache miss that failure reached the caller. On the
                // playback path the caller is StreamableLoader.loadTrack, so a like/save lookup could
                // stop a track from playing: 1146 (ru, SM-G781B, fresh Obtainium install) died in
                // prepare because Deezer refused favorite_song.getList for an anonymous session, which
                // isItemSaved was calling per track.
                // ⚠⚠ THE TYPE ALREADY SAID THIS WAS ALLOWED. All five fields are
                // NULLABLE on MediaState.Loaded precisely because "we could not find out" is a real
                // answer, and every consumer already renders it (the heart falls back to unfilled, the
                // library row to not-saved). `.getOrThrow()` was converting a representable unknown
                // into a fatal.
                // ⚠️ THE FAILURE IS STILL REPORTED, JUST NOT TO THE USER: see
                // [probeOrNull]. A snackbar per track on a failing queue is noise, and throwableFlow
                // would deliver exactly that.
                // ⚠⚠ AND THE STATE REMEMBERS THAT IT IS INCOMPLETE, WHICH IS THE
                // OTHER HALF OF DEGRADING AT ALL. This state is written to the cache below like any
                // other, and on the playback path a cache hit SKIPS all five probes - so without the
                // marker one transient refusal would leave that track's heart unfilled permanently.
                // See MediaState.Loaded.probesDegraded and the preferCache arm above.
                // ⚠️ A PLAIN MutableList IS SAFE HERE: the five awaits are
                // evaluated in order, on this one coroutine, as the constructor's arguments - the
                // async blocks run concurrently but nothing adds to this list except these five
                // sequential calls.
                val failedProbes = mutableListOf<String>()
                val newState = MediaState.Loaded(
                    item = new,
                    extensionId = extension.id,
                    isSaved = isSaved.await()
                        .probeOrNull(extension.id, "isItemSaved", failedProbes),
                    isFollowed = isFollowed.await()
                        .probeOrNull(extension.id, "isFollowing", failedProbes),
                    followers = followers.await()
                        .probeOrNull(extension.id, "getFollowersCount", failedProbes),
                    isLiked = isLiked.await()
                        .probeOrNull(extension.id, "isItemLiked", failedProbes),
                    isHidden = isHidden.await()
                        .probeOrNull(extension.id, "isItemHidden", failedProbes),
                    // [2026-12-06] Or a song whose extension has no radio at all: Start radio then runs the fallback
                    // (PlayerCallback.trackRadio -> PlayerRadio.noStationBridge). Same check as the bridge.
                    showRadio = new.isRadioSupported && extension.isClient<RadioClient>() ||
                            new is Track && RadioFallback.hasNoRadio(extension, new),
                    showShare = new.isShareable && extension.isClient<ShareClient>(),
                    probesDegraded = failedProbes.isNotEmpty(),
                    // [2026-12-21] Asked for just now, so [refreshCover] waits its week.
                    coverCheckedAt = System.currentTimeMillis(),
                )
                val fileCache = app.awaitFileCache()
                val id = mediaStateId(extension.id, newState.item.id, newState.item::class)
                fileCache.putData(id, newState)
                newState
            }
            // ⚠️ THIS FALLBACK IS CURRENTLY HIDING A REAL DEFECT — see UnifiedExtension.loadTrack.
            // Every RESTORED Unified track throws there (its `extension_id` extra is destroyed on save by
            // toSlim) and lands here, where a previously-cached MediaState.Loaded is served instead. The
            // queue plays, nothing is reported, and restored tracks are silently never re-resolved.
            // That accident is also load-bearing: because the throw precedes any I/O, the cached copy is
            // served INSTANTLY, which is what makes an offline restore work. Correcting the stamp without
            // making this ordering explicit for the playback call site would turn each restored track into
            // a network attempt that must time out first. Read that note before changing either.
            result.getOrElse {
                getMedia<T>(app, extension.id, state.item.id, state.item::class).getOrNull()
                    ?: throw it
            }
        }
    }

    /**
     * ⚠⚠ THE Oct 25 RULE, APPLIED TO THIS STORE: A PERSISTED VERDICT MUST NEVER OUTLIVE A LIST RELOAD.
     * It was applied to the saved queue and History (HistoryEntity.resetPlayable) and missed here. An
     * entry's isPlayable is whatever its STUB carried when [loadMedia] wrote it -
     * DeezerTrackClient.loadTrack returns the stub or a copy of it - and a stub carries Playable.No
     * when it came from a marked row: the long-press sheet or track page (MediaViewModel) on a dimmed
     * row, or an Android Auto marked head (droppingUnplayable(keepFirst = true); the car shows no
     * dimming). A hit then served that No for ever, and StreamableLoader.loadServer throws on it before
     * any request: an instant silent skip of a row the list shows as playable.
     * ⚠⚠ A CALLER'S Yes IS ALSO "UNKNOWN", SO IT OVERRIDES ONLY A STORED No. resetPlayable writes Yes
     * (the type's default, read everywhere as "no opinion"), so History and restored-queue stubs say
     * Yes without knowing. A stored RegionLocked / Unreleased therefore survives a caller Yes; the
     * safety net in StreamableLoader.load re-resolves that case if it fails. Any non-Yes caller verdict
     * comes from a list and wins outright.
     * ⚠️ ON A HIT ONLY. On a miss the verdict comes from the extension's loadTrack just now, which is at
     * least as fresh as the caller's, and some extensions may report availability only there.
     * ⚠️ READ-TIME, so entries already on disk are covered without a migration; nothing is written back.
     * ⚠️ A THIRD HAND-REBUILD OF MediaState.Loaded (with setTrackLiked) - mirror new fields here too.
     * [2026-10-30] And a fourth: TrackInfoViewModel.withInfoDetails.
     * [2026-12-26] A podcast episode also takes the caller's show (Track.album) when the stored copy has none. Deezer's episodes have
     * one since today (DeezerParser.toEpisode) and a stored copy never expires, so an episode played before the update would show
     * its podcast's name and lose it once loaded. Songs are untouched, and a stored show stays.
     */
    @PublishedApi
    internal fun <T : EchoMediaItem> withCallerVerdict(
        stub: T, hit: MediaState.Loaded<T>,
    ): MediaState.Loaded<T> {
        val stored = hit.item as? Track ?: return hit
        val callerTrack = stub as? Track ?: return hit
        val caller = callerTrack.isPlayable
        val keepStored = caller == Track.Playable.Yes && stored.isPlayable !is Track.Playable.No
        val verdict = if (keepStored) stored.isPlayable else caller
        val album = stored.album ?: callerTrack.album?.takeIf { stored.type == Track.Type.Podcast }
        if (stored.isPlayable == verdict && stored.album == album) return hit
        @Suppress("UNCHECKED_CAST")
        return MediaState.Loaded(
            extensionId = hit.extensionId,
            item = stored.copy(isPlayable = verdict, album = album) as T,
            isFollowed = hit.isFollowed,
            followers = hit.followers,
            isSaved = hit.isSaved,
            isLiked = hit.isLiked,
            isHidden = hit.isHidden,
            showRadio = hit.showRadio,
            showShare = hit.showShare,
            probesDegraded = hit.probesDegraded,
            coverCheckedAt = hit.coverCheckedAt,
        )
    }

    suspend inline fun <reified T : EchoMediaItem> loadItem(
        extension: Extension<*>, item: T,
    ) = runCatching {
        when (item) {
            is Artist -> extension.getAs<ArtistClient, Artist> { loadArtist(item) }
            is Album -> extension.getAs<AlbumClient, Album> { loadAlbum(item) }
            is Playlist -> extension.getAs<PlaylistClient, Playlist> { loadPlaylist(item) }
            is Track -> extension.getAs<TrackClient, Track> { loadTrack(item, false) }
            is Radio -> extension.getAs<RadioClient, Radio> { loadRadio(item) }
        }.getOrThrow() as T
    }

    /**
     * ⚠⚠ THERE IS NO CACHE HERE, AND ITS ABSENCE IS LOAD-BEARING - DO NOT RE-ADD ONE.
     * Upstream cached every resolved [Streamable.Media] under "media-<extId>-<trackId>-<streamableId>"
     * and read it back as a failure fallback; that code was present at the fork point (f2108206) and
     * a401b5e1 (2026-05-08) deleted both halves.
     * ⚠️ NO REASON IS RECORDED ANYWHERE - not in the commit message, not in any code
     * comment. The substance of a401b5e1 is the AudioFocusListener rewrite plus
     * setAudioAttributes(audioAttributes, false); the cache deletion rode along. So treat the cost of
     * re-adding it as UNKNOWN, not zero.
     *
     * RECONSTRUCTION, AND IT IS INFERENCE FROM TODAY'S SOURCE RATHER THAN THE RECORDED REASON. Two
     * concrete hazards a cached Streamable.Media would carry:
     *   - [Streamable.Raw] declares its streamProvider @Transient, so a DESERIALIZED Raw media has a
     *     null provider and NPEs on RawDataSource.open's `streamProvider!!`. Per the note there, a
     *     non-IOException escaping open() becomes UnexpectedLoaderException - NON-RETRIABLE - and the
     *     whole track dies.
     *   - Streamable.Source.Http serializes its request, so a hit replays a possibly-expired signed
     *     URL into PlayerEventListener.onPlayerError's 401/403 re-resolve.
     *
     * ⚠⚠ AND preferCache'S WHOLE SOUNDNESS ARGUMENT DEPENDS ON THIS STAYING EMPTY.
     * [loadMedia] is allowed to serve an arbitrarily old MediaState.Loaded on the playback path
     * precisely because "a cached MediaState.Loaded carries NO STREAM URL" - streams are resolved
     * HERE, fresh, on every play. A cache at this function makes that sentence false and hands an
     * expired URL to a restored queue. If a stream-media cache is ever wanted again, the preferCache
     * note has to be re-argued FIRST, not amended afterwards.
     */
    suspend fun loadStreamableMedia(
        app: App, extension: Extension<*>, track: Track, streamable: Streamable,
    ) = extension.getAs<TrackClient, Streamable.Media> {
        loadStreamableMedia(streamable, false)
    }

    suspend fun getTracks(
        app: App, extensionId: String, item: EchoMediaItem,
    ) = runCatching {
        if (item !is EchoMediaItem.Lists) return@runCatching null
        val itemId = item.id
        // Playlist tracks live in an isolated durable store (canonical re-resolve is expensive). Instant
        // cached read, age-agnostic; loadTracks owns the TTL/revalidate decision.
        val durableFolder = if (item.carriesExpiry()) null else when (item) {
            is Playlist -> DURABLE_PLAYLIST_FOLDER
            is Album -> DURABLE_ALBUM_FOLDER
            else -> null
        }
        if (durableFolder != null) {
            val cached = readTracksEntry(app, itemId, durableFolder, extensionId)
            // [2026-11-07] With the stored marks: this is the page's first paint, and the store's rows hold no verdicts.
            if (cached != null) return@runCatching cached.tracks.withStoredMarks(app, extensionId).toFeed()
        }
        getFeed<Track>(app, extensionId, "$itemId-tracks") { it }
    }

    suspend fun loadTracks(app: App, extension: Extension<*>, item: EchoMediaItem) = runCatching {
        if (item is Playlist) return@runCatching loadPlaylistTracksCached(app, extension, item)
        if (item is Album) return@runCatching loadAlbumTracksCached(app, extension, item)
        val feed = when (item) {
            is Album -> null // handled above
            is Radio -> extension.getAs<RadioClient, Feed<Track>> { loadTracks(item) }
            is Artist -> null
            is Track -> null
            is Playlist -> null // handled above
        }?.getOrThrow() ?: return@runCatching null
        savingFeed(app, extension, "${item.id}-tracks", feed)
    }

    // ══ SHARED IN-FLIGHT / SHORT-TTL LAYER ══
    // One map serving two jobs that are the same object at different points in its life:
    //   a RUNNING Deferred  -> in-flight dedup. A second caller for the same key joins it instead of
    //                          issuing an identical second request.
    //   a COMPLETED Deferred -> a short-lived memory cache. await() on a finished Deferred returns its
    //                          value immediately.
    // Before this, Cached had no dedup at all: two concurrent callers for one playlist both fetched. That
    // is a real sequence, not a theoretical one - it is exactly what a prefetch warm followed by the user
    // tapping the item produces, and without this the tap would race a second identical request and make
    // the warmed case SLOWER than the unwarmed one.
    //
    // Owned by app.scope, NOT the caller's scope. The whole point is that the work outlives whichever
    // caller happened to start it: a caller cancelled mid-flight (collectLatest restarting, a fragment
    // going away) must not take the shared result down with it. app.scope carries a SupervisorJob and an
    // exception handler, so a failed child cannot escalate.
    //
    // ⚠️ EVICTION ON FAILURE IS DELIBERATE, AND IT IS THE ONE PLACE THE TWO JOBS DISAGREE. Read before
    // "simplifying" it away:
    //   a CONCURRENT caller SHOULD share a failure - it is awaiting the same Deferred, it asked at the
    //     same time, and issuing a second request for something that just failed helps nobody;
    //   a LATER caller MUST NOT inherit it - a five-minute-old failure is not evidence about now, and
    //     caching it would turn one transient network error into five minutes of a dead playlist with no
    //     way for the user to retry except pull-to-refresh.
    // So the entry is removed the moment it completes exceptionally, via invokeOnCompletion. Anyone already
    // awaiting still gets the throw (dedup half); anyone arriving afterwards finds nothing and starts fresh
    // (cache half). Removing by VALUE (`remove(key, fresh)`) so a newer entry that replaced this one is
    // never clobbered.
    // This reads like a bug - "why does the cache drop failures immediately?" - which is why it is spelled
    // out here rather than left to be inferred from a one-line remove().
    private const val MEMORY_TTL_MS = 5L * 60 * 1000

    private val inFlightTracks = ConcurrentHashMap<String, Pair<Long, Deferred<List<Track>>>>()

    /**
     * Emits a playlist id when a background revalidation found a DIFFERENT track list and wrote it.
     *
     * ⚠⚠ ONLY ON AN ACTUAL DIFFERENCE, WHICH IS WHAT KEEPS SCROLL POSITION. The page
     * re-reads the store on each emission, so emitting for an unchanged playlist would rebuild the
     * feed - and blank it for a frame - on every open. The id-sequence comparison in
     * [loadPlaylistTracksCached] is therefore load-bearing, not an optimisation.
     * Replay 0 and a small buffer: a page that is not open has nothing to update, and a missed
     * emission costs one stale paint that the next open corrects.
     */
    private val tracksRevalidated = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val tracksRevalidatedFlow = tracksRevalidated.asSharedFlow()

    /**
     * Emits (playlist id, verdicts of its marked rows) when the background dead-song check for an open page
     * finds rows to dim. ⚠⚠ NOT A SWAP-IN: the page applies these to the rows it already shows
     * (FeedAdapter.playableMarks), with no feed reload - no blank frame, no scroll jump. Routing marks through
     * [tracksRevalidated] would rebuild the whole feed, which is exactly what that flow's note warns against.
     */
    private val tracksMarked =
        MutableSharedFlow<Pair<String, Map<String, Track.Playable>>>(extraBufferCapacity = 8)
    val tracksMarkedFlow = tracksMarked.asSharedFlow()

    /**
     * The marks pass for an open playlist page (2026-11-02). Deezer's loadTracks no longer waits for its dead-song
     * check, so rows arrive with only the verdicts already known and AVAILABILITY_PENDING_EXTRA on each. This asks
     * once more with AVAILABILITY_AWAIT_EXTRA, which waits for that check and returns the same rows marked - no
     * second getSongs, no second check (DeezerPlaylistClient.loadTracks) - and emits the dimmed ones to the page.
     * ⚠️ OPT-IN BY THE ROWS: nothing runs unless a row carries the pending extra, which only Deezer writes, so no
     * other extension gets a second request. Background on app.scope, failures swallowed (a missed pass costs only
     * the dimming; the 1148 skip handles a dead song either way). Its own memo key, so a page reopened inside
     * MEMORY_TTL_MS re-emits from the memo without asking again.
     * [CORRECTED 2026-11-04] "Nothing runs unless a row carries the pending extra" dropped the marks of a list whose
     * verdicts were ALL known already: a page reopened after MEMORY_TTL_MS but inside the verdicts' 30 minutes paints
     * the store's all-Yes rows, the fresh rows carry no pending extra, and nothing dimmed them or kept them out of
     * Play and Shuffle. Such rows are now read as they are. The opt-in still holds for the REQUEST: only a pending row
     * asks the extension again, so no other extension gets a second one.
     */
    private fun launchMarksPass(app: App, extension: Extension<*>, item: Playlist, rows: List<Track>) {
        app.scope.launch {
            runCatching {
                val marked = if (rows.none { it.extras[AVAILABILITY_PENDING_EXTRA] == "1" }) rows
                else coalescedTracks(app, MEMO_MARKS_PREFIX + canonicalId(item.id)) {
                    val awaiting = item.copy(extras = item.extras + (AVAILABILITY_AWAIT_EXTRA to "1"))
                    extension.getAs<PlaylistClient, Feed<Track>> { loadTracks(awaiting) }
                        .getOrThrow().loadAllBounded()
                }.tracks
                val marks = marked.filter { it.isPlayable != Track.Playable.Yes }
                    .associate { it.id to it.isPlayable }
                rememberMarks(app, extension.id, marked)
                if (marks.isNotEmpty()) tracksMarked.emit(item.id to marks)
            }
        }
    }

    /**
     * ⚠⚠ THE LATEST MARKS PER PLAYLIST, BY canonicalId, SO A START THAT BYPASSES THE EXTENSION'S LIST LOAD STILL BUILDS
     * THE QUEUE THE PAGE WOULD (2026-11-04). MEMORY ONLY, per the Oct 25 rule that a stored verdict must not outlive a
     * reload: the store holds no verdicts (toTracksCacheSlim), and a bust clears this too (bustTracksCache).
     * KNOWN_MARKS_TTL_MS mirrors DeezerApi.AVAIL_TTL_MS, the lifetime of the verdicts behind these. It counts from the
     * pass, and rows can carry a verdict up to that old already, so a mark can reach about twice that at worst.
     * [CORRECTED 2026-11-07] Now ON DISK, BY TRACK ID per extension (MARKS_FOLDER), not per playlist in memory: the app's
     * copy of the extension's verdicts, so every route that paints rows before the extension answers - the playlist page
     * from its store, an album page inside its 24 h, the stored-copy start and the joins - shows a known dead song on the
     * first frame. The Oct 25 rule no longer holds for these verdicts: the extension re-checks one older than 24 h, and
     * every answer it returns rewrites this copy (rememberMarks: a No is kept, a Yes removes the mark). A bust no longer
     * clears it. Why: on 1172/1173 dead liked songs showed as playable because the screen never updated after the check.
     * Marks for songs no list has shown for MARKS_UNSEEN_DROP_MS are dropped. Playable.No only; nothing else is stored.
     */
    private const val MARKS_FOLDER = "playable-marks"
    private const val MARKS_UNSEEN_DROP_MS = 30L * 24 * 60 * 60 * 1000
    // A kept mark's seenAt moves at most this often, so a pass does not rewrite the file every time.
    private const val MARKS_SEEN_STEP_MS = 24L * 60 * 60 * 1000
    private val storedMarks = ConcurrentHashMap<String, ConcurrentHashMap<String, StoredMark>>()

    // [extensionId]'s marks, read from disk the first time.
    private suspend fun marksOf(app: App, extensionId: String): ConcurrentHashMap<String, StoredMark> =
        storedMarks[extensionId] ?: withContext(Dispatchers.IO) {
            storedMarks.computeIfAbsent(extensionId) {
                val now = System.currentTimeMillis()
                val stored = app.context.getFromCache<StoredMarks>(extensionId, MARKS_FOLDER, durable = true)
                ConcurrentHashMap(stored?.marks.orEmpty().filterValues { now - it.seenAt <= MARKS_UNSEEN_DROP_MS })
            }
        }

    /**
     * Records the verdicts on rows an extension just returned: a No is kept, a Yes removes the mark (the extension holds
     * no dead verdict for it). ⚠️ ONLY ROWS FROM THE EXTENSION: rows painted from a store carry Yes for "no opinion", and
     * passing them would erase every mark. Callers: launchMarksPass, loadAlbumTracksCached's fetch, FeedData.runMarksPass.
     */
    suspend fun rememberMarks(app: App, extensionId: String, tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val marks = marksOf(app, extensionId)
        val now = System.currentTimeMillis()
        var changed = false
        tracks.forEach { track ->
            val verdict = track.isPlayable
            if (verdict is Track.Playable.No) {
                val old = marks[track.id]
                if (old == null || old.reason != verdict.reason || now - old.seenAt >= MARKS_SEEN_STEP_MS) {
                    marks[track.id] = StoredMark(verdict.reason, now)
                    changed = true
                }
            } else if (verdict == Track.Playable.Yes && marks.remove(track.id) != null) changed = true
        }
        if (!changed) return
        withContext(Dispatchers.IO) {
            marks.entries.removeIf { now - it.value.seenAt > MARKS_UNSEEN_DROP_MS }
            app.context.saveToCache(extensionId, StoredMarks(HashMap(marks)), MARKS_FOLDER, durable = true)
        }
    }

    // As FeedAdapter.marked: only a Yes row takes a mark, and a row's own verdict stands.
    // [CORRECTED 2026-11-07] Was withKnownMarks(item), the list's marks from memory; now the extension's marks by track id.
    private suspend fun List<Track>.withStoredMarks(app: App, extensionId: String): List<Track> {
        val marks = marksOf(app, extensionId)
        if (marks.isEmpty()) return this
        return map { track ->
            if (track.isPlayable != Track.Playable.Yes) track
            else marks[track.id]?.let { track.copy(isPlayable = Track.Playable.No(it.reason)) } ?: track
        }
    }

    /**
     * ⚠⚠ THE STORED COPY AS A PLAY OR SHUFFLE START, WITH THE REFRESH GOING ON BEHIND IT (2026-11-04). 3.8 s of a
     * long-press Shuffle on a 1,884-song playlist was the live reload; the page's own buttons already start from these
     * rows. Null means use the live path: no entry, an item with its own expiry, or an empty one, which is not
     * evidence of an empty playlist (see revalidatePlaylistTracks).
     * ⚠️ WHAT THE TRADE IS. An edit in Gladix shows at once: the editor's save writes this store and every other edit
     * deletes it (writePlaylistTracksCache, bustTracksCache). An edit made elsewhere has no signal, so it can miss the
     * first start after it, and the running queue stays as it started; the refresh below corrects the next one.
     * [loaded] is the count guard's condition: a loaded playlist's trackCount differing from the stored size means an
     * add or remove elsewhere, so that start goes live. It cannot catch a reorder or a same-size swap. An age limit
     * would not work: savedAtMs does not move when a refresh finds nothing changed.
     * ⚠️ AN UNLOADED ITEM REFRESHES MEMORY ONLY, THE SAME SAFETY ARGUMENT AS warmPlaylistTracks: a thin feed-row item
     * must not write the durable store. The memo it fills is what the next start or page open joins.
     */
    suspend fun storedPlaylistStart(
        app: App, extension: Extension<*>, item: Playlist, loaded: Boolean,
    ): List<Track>? {
        if (item.carriesExpiry()) return null
        val cached = withContext(Dispatchers.IO) { readTracksEntry(app, item.id, DURABLE_PLAYLIST_FOLDER, extension.id) }
            ?: return null
        if (cached.tracks.isEmpty()) return null
        val count = item.trackCount
        if (loaded && count != null && count != cached.tracks.size.toLong()) return null
        if (loaded) revalidatePlaylistTracks(app, extension, item, cached)
        else refreshPlaylistMemo(app, extension, item)
        return cached.tracks.withStoredMarks(app, extension.id)
    }

    // The memo half of revalidatePlaylistTracks, for storedPlaylistStart's unloaded item. Failures swallowed: a refresh
    // nobody is waiting for must not surface, and coalescedTracks evicts the failed entry.
    private fun refreshPlaylistMemo(app: App, extension: Extension<*>, item: Playlist) {
        val key = memoKey(MEMO_PLAYLIST_PREFIX, extension.id, item.id)
        app.scope.launch {
            runCatching {
                val rows = coalescedTracks(app, key) {
                    val asked = if (!recheckRequested(listKey(MEMO_PLAYLIST_PREFIX, item.id))) item
                    else item.copy(extras = item.extras + (AVAILABILITY_RECHECK_EXTRA to "1"))
                    extension.getAs<PlaylistClient, Feed<Track>> { loadTracks(asked) }
                        .getOrThrow().loadAllBounded()
                }.tracks
                launchMarksPass(app, extension, item, rows)
            }
        }
    }

    /**
     * The playlist's track list if the page has already loaded it or is loading it right now (the shared memo),
     * else null. For PlayerCallback.listTracks: Play or Shuffle that cannot reuse the page's rows joins the page's
     * own load instead of starting a second getSongs. ⚠️ NEVER STARTS A LOAD: with no live entry the caller keeps
     * its own path, so a paged extension's first-page start and background fill (playItem) are unchanged.
     */
    suspend fun joinPlaylistTracks(app: App, extensionId: String, item: Playlist): List<Track>? =
        inFlightTracks[memoKey(MEMO_PLAYLIST_PREFIX, extensionId, item.id)]
            ?.takeIf { System.currentTimeMillis() - it.first <= MEMORY_TTL_MS }
            ?.second?.await()?.withStoredMarks(app, extensionId)

    /**
     * [joinPlaylistTracks] for a start that has stored rows to fall back on: the memo only if it has already finished, else null.
     * ⚠️ A START NEVER WAITS ON A BACKGROUND REFRESH (2026-11-06). 1170: a second long-press about 7 s after the first waited about
     * 3 s for the refresh the first had launched (inferred from the timestamps; no line stamps the await). A refresh that failed
     * would also have thrown out of the join with a good stored copy available, hence the runCatching.
     * No second getSongs follows: storedPlaylistStart's refresh goes through coalescedTracks, which reuses the running job.
     */
    suspend fun finishedPlaylistTracks(app: App, extensionId: String, item: Playlist): List<Track>? =
        inFlightTracks[memoKey(MEMO_PLAYLIST_PREFIX, extensionId, item.id)]
            ?.takeIf { System.currentTimeMillis() - it.first <= MEMORY_TTL_MS }
            ?.second?.takeIf { it.isCompleted }
            ?.let { runCatching { it.await() }.getOrNull() }?.withStoredMarks(app, extensionId)


    /**
     * [fetched] is false when the list came from the 5-minute memo rather than from a real request.
     *
     * ⚠⚠ IT GATES THE DURABLE WRITE, AND THAT IS WHY IT EXISTS. Writing a memo hit to
     * disk re-stamps savedAtMs, which RENEWS the 24h lease on data we did not just verify - so a
     * bust followed by a load inside the memo window used to cement the stale list for another day
     * instead of clearing it. Only a real fetch may (re)start the lease.
     */
    private class CoalescedTracks(val tracks: List<Track>, val fetched: Boolean)

    private suspend fun coalescedTracks(
        app: App, key: String, block: suspend () -> List<Track>,
    ): CoalescedTracks {
        val now = System.currentTimeMillis()
        // Opportunistic sweep. No timer, no eviction thread: the map only ever holds keys somebody asked
        // for recently, and it is swept on every call, so it cannot grow unbounded.
        // [CORRECTED 2026-12-29] It could not grow without end, but the LAST lists stayed for good: only another call swept them.
        // Measured on the PC: every track of 100 opened albums was still held after the 5 minutes. See dropWhenExpired.
        inFlightTracks.entries.removeIf { now - it.value.first > MEMORY_TTL_MS }
        var created: Pair<Long, Deferred<List<Track>>>? = null
        val entry = inFlightTracks.compute(key) { _, existing ->
            if (existing != null && now - existing.first <= MEMORY_TTL_MS) existing
            else (now to app.scope.async { block() }).also { created = it }
        }!!
        // Registered OUTSIDE compute: compute holds the bin lock, and a completion handler that mutates the
        // same map from inside it is a deadlock waiting for a fast-failing block.
        created?.let { fresh ->
            fresh.second.invokeOnCompletion { cause ->
                if (cause != null) inFlightTracks.remove(key, fresh)
            }
            dropWhenExpired(app, key, now)
        }
        return CoalescedTracks(entry.second.await(), created != null)
    }

    /**
     * Lets go of the [inFlightTracks] entry made at [madeAt] once it is past MEMORY_TTL_MS (2026-12-29). Every reader already
     * refuses an entry that old, so this only frees memory: nothing loads later or more often.
     * Holds the key and the time, never the entry, so a list replaced or busted earlier is freed at once, as before.
     */
    private fun dropWhenExpired(app: App, key: String, madeAt: Long) {
        app.scope.launch {
            delay(MEMORY_TTL_MS + 1)
            inFlightTracks.computeIfPresent(key) { _, entry -> entry.takeIf { it.first != madeAt } }
        }
    }

    // Durable SWR on top of the canonical re-resolve. Within TTL: pure short-circuit (no fetch, no
    // revalidate). Otherwise fetch via the extension (the song.getListData re-resolve path), materialize
    // (Deezer = PagedData.Single → one page), store slim {now, tracks}, and return the fresh tracks.
    private suspend fun loadPlaylistTracksCached(
        app: App, extension: Extension<*>, item: Playlist,
    ): Feed<Track> {
        // See carriesExpiry: an item with its own expiry skips BOTH the read and the write below, so it
        // falls through to the coalesced fetch every open and is never served from disk.
        val durable = !item.carriesExpiry()
        val cached = if (!durable) null
        else readTracksEntry(app, item.id, DURABLE_PLAYLIST_FOLDER, extension.id)
        // ⚠⚠ PAINT FROM THE STORE AT ANY AGE, THEN REVALIDATE IN THE BACKGROUND.
        // This replaced the 24h short-circuit on 2026-10-15. The short-circuit meant no fetch at
        // all for a day, so a playlist edited elsewhere - or edited HERE through a path that did not
        // bust the entry - stayed wrong for up to 24h, which is what a reporter saw after a reorder.
        // The cost of the replacement is bounded by the throttle in [revalidatePlaylistTracks]: at
        // most one playlist.getSongs per playlist per MEMORY_TTL_MS, and none at all on a library
        // scroll. ALBUMS KEEP THE 24h RULE - see the note at TRACKS_TTL_MS.
        // ⚠️ THE PAINT IS STILL INSTANT AND STILL OFFLINE-SAFE. The cached list is
        // returned synchronously here; the revalidation is a detached job on app.scope whose failure
        // is swallowed, so "offline = paint and skip" needs no code of its own.
        // ⚠️ A CHANGE MARKER WOULD MAKE THIS CHEAPER AND IS DELIBERATELY NOT BUILT
        // YET. Deezer has no snapshot id - verified 2026-10-15 against
        // music-assistant/deezer-python-gql's schema.graphql, where type Playlist carries
        // creationDate and lastModificationDate and the only checksum in the whole schema is
        // TrackMediaChecksums (per track encoding). The gateway equivalent is DATE_MOD, which
        // deezer.pagePlaylist already returns on every open, so comparing it against a stored copy
        // could skip the getSongs entirely. TWO THINGS BLOCK IT, both unverified rather than hard:
        //   1. whether playlist.updateOrder bumps DATE_MOD AT ALL is not established. No
        //      open-source client documents which mutations touch it, and a reorder is precisely
        //      the case that matters. One measurement settles it: reorder, then diff the raw
        //      DATE_MOD from pagePlaylist before and after.
        //   2. the value is not reachable from here today. DeezerParser.toDate parses
        //      "yyyy-MM-dd" or "yyyy-MM-dd HH:mm:ss" and DISCARDS the time, so
        //      Playlist.creationDate is day-granularity and cannot separate two edits on one day.
        //      A usable marker needs the raw string in Playlist.extras - an extension change.
        if (cached != null) {
            revalidatePlaylistTracks(app, extension, item, cached)
            // [2026-11-07] With the stored marks, so a known dead song is dimmed on the first frame (see storedMarks).
            return cached.tracks.withStoredMarks(app, extension.id).toFeed()
        }

        // canonicalId for the MEMORY key, raw item.id for the DURABLE key, and the difference is
        // load-bearing. Some extensions return a canonicalized id from loadItem - YouTube Music strips a
        // "VL" playlist prefix - so the same playlist reaches us as "VLPLaJ..." from a feed row and
        // "PLaJ..." after loading. The durable entry is only ever written from a real open, which always
        // carries the loaded id, so it is self-consistent on the raw value. The memory entry is the one a
        // prefetch warm (unloaded id) and a user tap (loaded id) must BOTH hit, so it has to normalize or
        // every warm would silently miss and the feature would do nothing at all.
        val result = coalescedTracks(app, memoKey(MEMO_PLAYLIST_PREFIX, extension.id, item.id)) {
            val asked = if (!recheckRequested(listKey(MEMO_PLAYLIST_PREFIX, item.id))) item
            else item.copy(extras = item.extras + (AVAILABILITY_RECHECK_EXTRA to "1"))
            val feed = extension.getAs<PlaylistClient, Feed<Track>> { loadTracks(asked) }.getOrThrow()
            feed.loadAllBounded()
        }
        // result.fetched: only a REAL request may write the store or renew the 24h lease. See the
        // note on CoalescedTracks - a memo hit written here is what turned a bust into a renewal.
        if (durable && result.fetched) app.context.saveToCache(
            "${item.id}-tracks",
            CachedPlaylistTracks(
                savedAtMs = System.currentTimeMillis(),
                tracks = result.tracks.map { it.toTracksCacheSlim() },
                schema = TRACKS_SCHEMA,
                extensionId = extension.id,
            ),
            DURABLE_PLAYLIST_FOLDER, durable = true
        )
        launchMarksPass(app, extension, item, result.tracks)
        return result.tracks.toFeed()
    }

    /**
     * Background re-read of a playlist's tracks, launched from an OPEN of its page and nowhere else.
     *
     * ⚠⚠ NEVER FROM [warmPlaylistTracks], AND THAT IS STRUCTURAL RATHER THAN A FLAG.
     * The Aug 30 library-scroll warm calls [coalescedTracks] directly and never reaches
     * [loadPlaylistTracksCached], so scrolling past fifty playlists cannot fire fifty getSongs
     * calls. Do not "tidy" the warm by routing it through the cached loader - that one change
     * would turn a scroll into a request storm.
     * ⚠️ THROTTLED BY [coalescedTracks] ITSELF, WHICH IS WHY THERE IS NO SEPARATE
     * GUARD HERE. A live memo entry (fetched, or in flight, within MEMORY_TTL_MS) is JOINED rather
     * than replaced, so this cannot issue a second request for the same playlist inside that
     * window - the worst case stays one getSongs per playlist per 5 minutes however often the page
     * is opened, which is the whole point of the throttle.
     * ⚠️ JOINING RATHER THAN SKIPPING IS DELIBERATE, and it closes a case an early
     * return left open: the Aug 30 library-scroll warm fills the memo WITHOUT writing the durable
     * store, so a playlist whose stored entry was older than the warm would have painted the older
     * list while a fresher one sat unused in the memo until it aged out. Joining compares that
     * fresher list and swaps it in, at no extra request.
     * ⚠️ THE TRUST WINDOW WINS OVER A FETCH. Inside TRUST_WINDOW_MS of our own save
     * the list we wrote is authoritative and a fetched one is discarded - see
     * [CachedPlaylistTracks]. The fetch is still allowed to happen (it warms the memo and costs
     * nothing extra); only the replacement is suppressed.
     * ⚠️ SWAPS IN ONLY ON AN ID-SEQUENCE DIFFERENCE, which is deliberate twice over:
     * it catches a reorder (same set, different order), and it ignores the field-level churn a
     * re-resolve produces (covers, fallbacks, availability). The second half is what keeps this
     * cheap: ANY emission reaching FeedData makes it null both of its states and re-pull (see its
     * init, which collects extraLoadFlow), so an emission for an unchanged list is a visible rebuild
     * of the feed on every open. The filter belongs here, where the comparison is possible.
     */
    private fun revalidatePlaylistTracks(
        app: App, extension: Extension<*>, item: Playlist, cached: CachedPlaylistTracks,
    ) {
        val key = memoKey(MEMO_PLAYLIST_PREFIX, extension.id, item.id)
        app.scope.launch {
            runCatching {
                val result = coalescedTracks(app, key) {
                    // A bust followed by a known-good write (a playlist save) paints from the store, so this is
                    // the fetch that carries the re-check - see bustTracksCache.
                    val asked = if (!recheckRequested(listKey(MEMO_PLAYLIST_PREFIX, item.id))) item
                    else item.copy(extras = item.extras + (AVAILABILITY_RECHECK_EXTRA to "1"))
                    extension.getAs<PlaylistClient, Feed<Track>> { loadTracks(asked) }
                        .getOrThrow().loadAllBounded()
                }
                // ⚠⚠ THIS PATH WRITES WHETHER OR NOT IT FETCHED, UNLIKE THE ONE IN
                // [loadPlaylistTracksCached], AND THE ASYMMETRY IS INTENDED. There, a write from a
                // memo hit would renew a 24h READ lease on unverified data - the defect that turned
                // a bust into a renewal. Here there is no read lease left to renew (playlists no
                // longer short-circuit on age), and a joined memo list is by construction at least as
                // fresh as the stored one, so propagating it to disk is the correct outcome. The only
                // thing savedAtMs still gates for a playlist is [warmPlaylistTracks]' skip, where
                // suppressing a warm after a real list arrived is also correct.
                val fresh = result.tracks
                // Before the swap checks below: the page painted from the store, which holds no verdicts, so the
                // marks for those rows come from this pass whether or not the list itself changed.
                launchMarksPass(app, extension, item, fresh)
                // An empty result is not evidence of an empty playlist. DeezerPlaylistClient already
                // refuses to degrade a gateway error into an empty list, but a third-party extension
                // may not - so an empty fetch never replaces a non-empty cached list.
                if (fresh.isEmpty() && cached.tracks.isNotEmpty()) return@runCatching
                if (fresh.map { it.id } == cached.tracks.map { it.id }) return@runCatching
                val written = cached.writtenByUsAtMs
                if (written != null && System.currentTimeMillis() - written < TRUST_WINDOW_MS)
                    return@runCatching
                app.context.saveToCache(
                    "${item.id}-tracks",
                    CachedPlaylistTracks(
                        savedAtMs = System.currentTimeMillis(),
                        tracks = fresh.map { it.toTracksCacheSlim() },
                        schema = TRACKS_SCHEMA,
                        extensionId = extension.id,
                    ),
                    DURABLE_PLAYLIST_FOLDER, durable = true
                )
                tracksRevalidated.emit(item.id)
            }
        }
    }

    // PREFETCH ENTRY POINT. Fills the shared in-flight / memory layer for a playlist the user has not
    // opened, so a subsequent tap joins a running request or reads a completed one instead of starting its
    // own.
    //
    // (!) IT DELIBERATELY DOES NOT WRITE THE DURABLE STORE, and that asymmetry is the whole safety
    // argument. A warm is handed the UNLOADED feed-row item, because that is all a feed row has. Every
    // PLAYLIST loadTracks implementation checked reads only the id and routing extras - Deezer, Offline,
    // Unified, Spotify, Tidal - so a warm is safe for them. But third-party extensions are sideloaded and
    // unbounded, and Spotify's ALBUM loadTracks is a live example of the failure shape: handed an unloaded
    // item it SUCCEEDS and returns plausible-but-thinner data rather than throwing. If a warm could write
    // the durable store, one such extension would poison a 24h entry and the user would see a wrong or
    // empty track list for a day, with pull-to-refresh as the only escape.
    // Confining a warm to the 5-minute memory layer bounds that to one session while still delivering the
    // whole benefit, because the sequence this exists to serve - pause, then tap - happens in seconds. Only
    // a REAL open, which always passes the loaded item, writes the durable entry.
    //
    // Errors are swallowed: a warm that fails is a wasted request and nothing more, and must never surface
    // to a user who did not ask for it. coalescedTracks evicts the failed entry, so the tap that follows
    // starts clean rather than inheriting the failure.
    suspend fun warmPlaylistTracks(app: App, extension: Extension<*>, item: Playlist) {
        // Skip if the durable entry already covers it - warming something cached for 24h is pure waste.
        // Checked on the RAW id, because that is what the durable store is keyed on. For an extension that
        // canonicalizes (YouTube Music's "VL" prefix) this check can miss and warm unnecessarily, costing
        // one request; the result still lands correctly in the memory layer, which IS canonical-keyed.
        val cached = readTracksEntry(app, item.id, DURABLE_PLAYLIST_FOLDER, extension.id)
        if (cached != null && System.currentTimeMillis() - cached.savedAtMs < TRACKS_TTL_MS) return
        runCatching {
            coalescedTracks(app, memoKey(MEMO_PLAYLIST_PREFIX, extension.id, item.id)) {
                extension.getAs<PlaylistClient, Feed<Track>> { loadTracks(item) }.getOrThrow().loadAllBounded()
            }
        }
    }

    // Album equivalent of loadPlaylistTracksCached. Same shape deliberately, with three differences that
    // are real rather than cosmetic:
    //   AlbumClient.loadTracks returns a NULLABLE Feed - an album may legitimately have no track list at
    //     all. That is a structural property, not an empty result, so a null is returned WITHOUT caching:
    //     writing it as an empty list would make "this client does not expose tracks" indistinguishable
    //     from "this album has none", and the 24h TTL would make the confusion sticky.
    //   [AMENDED 2026-10-15] this line used to read "toAlbumSlim, not toPlaylistSlim - different
    //     context extra". Both are gone: the two slim forms differed only in which context key their
    //     extras allowlist kept, and that allowlist is what made every Unified track unplayable. One
    //     toTracksCacheSlim now serves both, so there is no album/playlist distinction left here.
    //   a separate durable folder - album and playlist ids share a string namespace (see the constants).
    private suspend fun loadAlbumTracksCached(
        app: App, extension: Extension<*>, item: Album,
    ): Feed<Track>? {
        // Same eligibility rule as the playlist path — see carriesExpiry. No album ships an expiry today;
        // it is here so the rule is genuinely general and does not have to be rediscovered when one does.
        val durable = !item.carriesExpiry()
        val cached = if (!durable) null
        else readTracksEntry(app, item.id, DURABLE_ALBUM_FOLDER, extension.id)
        // [2026-12-25] A PODCAST RELOADS ON EVERY OPEN, past both the 24 h copy and the 5-minute memo. Its rows carry the resume
        // position (Track.playedDuration) and its list grows, so both copies started episodes at an old position and hid new
        // episodes, since the 24 h copy came in (ba3f4519, Aug 30). Found on build 1215 (Pixel 10): an episode left at about 5 min
        // started at 0:00. The stored copy still paints first (getTracks) and stays if the reload fails, below.
        val isPodcast = item.type == Album.Type.Show
        // [2026-11-07] With the stored marks: inside its 24 h an album page paints only from here, whose rows hold no verdicts.
        if (!isPodcast && cached != null && System.currentTimeMillis() - cached.savedAtMs < TRACKS_TTL_MS)
            return cached.tracks.withStoredMarks(app, extension.id).toFeed()

        suspend fun fetch(): List<Track> {
            // See bustTracksCache: the first fetch after a bust re-checks the extension's verdicts.
            val asked = if (!recheckRequested(listKey(MEMO_ALBUM_PREFIX, item.id))) item
            else item.copy(extras = item.extras + (AVAILABILITY_RECHECK_EXTRA to "1"))
            val feed = extension.getAs<AlbumClient, Feed<Track>?> { loadTracks(asked) }.getOrThrow()
                ?: return emptyList()
            return feed.loadAllBounded()
        }
        val result = if (isPodcast) try {
            CoalescedTracks(fetch(), fetched = true)
        } catch (e: Exception) {
            // Leaving the page still cancels; any other failure keeps the stored copy, whatever its age.
            currentCoroutineContext().ensureActive()
            return (cached ?: throw e).tracks.withStoredMarks(app, extension.id).toFeed()
        }
        // "album:" prefix for the same reason the folders are separate: coalescedTracks is ONE map, and an
        // album and a playlist sharing an id string would otherwise share an in-flight entry and serve each
        // other's tracks. canonicalId for the same reason as the playlist path.
        else coalescedTracks(app, memoKey(MEMO_ALBUM_PREFIX, extension.id, item.id)) { fetch() }
        if (result.tracks.isEmpty()) return null
        // The extension's verdicts on these rows (markUnplayable), for the store paint above (2026-11-07).
        rememberMarks(app, extension.id, result.tracks)
        // Same rule as the playlist path above: a memo hit never renews the lease.
        if (durable && result.fetched) app.context.saveToCache(
            "${item.id}-tracks",
            CachedPlaylistTracks(
                savedAtMs = System.currentTimeMillis(),
                tracks = result.tracks.map { it.toTracksCacheSlim() },
                schema = TRACKS_SCHEMA,
                extensionId = extension.id,
            ),
            DURABLE_ALBUM_FOLDER, durable = true
        )
        return result.tracks.toFeed()
    }

    suspend fun getFeed(
        app: App, extensionId: String, item: EchoMediaItem,
    ) = run {
        if (item !is EchoMediaItem.Lists) return@run null
        val itemId = item.id
        getFeedShelf(app, extensionId, itemId)
    }

    suspend fun loadFeed(app: App, extension: Extension<*>, item: EchoMediaItem) = runCatching {
        val feed = when (item) {
            is Artist -> extension.getAs<ArtistClient, Feed<Shelf>> { loadFeed(item) }
            is Album -> extension.getAs<AlbumClient, Feed<Shelf>?> { loadFeed(item) }
            is Playlist -> extension.getAs<PlaylistClient, Feed<Shelf>?> { loadFeed(item) }
            is Track -> extension.getAs<TrackClient, Feed<Shelf>?> { loadFeed(item) }
            is Radio -> null
        }?.getOrThrow() ?: return@runCatching null
        savingFeed(app, extension, item.id, feed)
    }

    suspend fun loadLyrics(app: App, extension: Extension<*>, lyrics: Lyrics) = runCatching {
        val fileCache = app.awaitFileCache()
        val id = "lyrics-${extension.id}-${lyrics.id}"
        val loaded = extension.getAs<LyricsClient, Lyrics> {
            loadLyrics(lyrics)
        }.getOrElse { throwable ->
            fileCache.getData<Lyrics>(id).getOrNull() ?: throw throwable
        }
        fileCache.putData(id, loaded)
        loaded
    }

    suspend fun getLyricsFeed(
        app: App, extensionId: String, clientId: String, track: Track, query: String,
    ) = runCatching {
        val id = if (query.isEmpty()) "lyrics-$clientId-${track.id}" else "lyrics-search-$query"
        getFeed<Lyrics>(app, extensionId, id) { it }
    }

    suspend fun loadLyricsFeed(
        app: App, extension: Extension<*>, clientId: String, track: Track, query: String, byUser: Boolean = false,
    ) = runCatching {
        val feed = if (query.isEmpty()) extension.getAs<LyricsClient, Feed<Lyrics>> {
            searchTrackLyrics(
                clientId, if (byUser) track.copy(extras = track.extras + (LYRICS_REFRESH_EXTRA to "1")) else track
            )
        }.getOrThrow() else extension.getAs<LyricsSearchClient, Feed<Lyrics>> {
            searchLyrics(query)
        }.getOrThrow()
        val id = if (query.isEmpty()) "lyrics-$clientId-${track.id}" else "lyrics-search-$query"
        savingFeed(app, extension, id, feed)
    }

    /**
     * ⚠⚠ THE FEED CACHE MUST NOT PERSIST A STREAM TOKEN, AND THAT IS THE
     * WHOLE OF A BUG THAT LOOKED LIKE FOUR. TRACK_TOKEN is perishable; this cache is on disk and
     * served first on every open of Home, Library, Search and any expanded feed (HomeFragment,
     * LibraryFragment, SearchFragment, FeedFragment all call [getFeedShelf]). A track queued from a
     * cached feed therefore arrived with an HOURS-OLD token, and nothing pre-empts that:
     * DeezerTrackClient.loadTrack re-fetches only on an EMPTY token, so a stale one is
     * indistinguishable from a good one before the request (the note at createStreamableForQuality).
     * The track then had to FAIL first and be rescued by the ladder, which is where it went wrong.
     * ⚠️ THE TRACKS CACHE ALREADY DOES THIS - see [toTracksCacheSlim],
     * `toSlim().copy(extras = extras - "TRACK_TOKEN")`. That is why album and playlist pages never
     * showed this: their cached tracks have no token at all, so the empty-token self-heal runs and
     * they always play on a fresh one. This makes the feed cache behave the same way.
     * ⚠⚠ TOKEN ONLY, NEVER toSlim(). toSlim also drops streamables,
     * description and - critically - FALLBACK_ID, which a grafted favourite needs to play AT ALL
     * (DeezerLibraryClient.graftFavTrack). Removing one key is the fix; slimming here would trade
     * this bug for the Baby Beluga one.
     * ⚠️ STRIPPED ON READ, NOT ON WRITE, so caches already on disk are
     * covered without a migration. Costs one extra gateway fetch per track at play time, which is
     * the price a restored queue already pays by design.
     * ⚠⚠ [CORRECTED 2026-10-27] TWO CLAIMS ABOVE WERE WRONG, AND A THIRD IS UNCONFIRMED.
     *   "THIS MAKES THE FEED CACHE BEHAVE THE SAME WAY" - it covered the PAGE items only. The feed
     *   cache also stores each tab's Feed.Buttons (savingFeed's `Pair(buttons, bg)`), and
     *   Buttons.customTrackList is the DECLARED LIST that a Library -> Tracks tap actually queues
     *   (FeedClickListener's declaredTracks branch) - not the row. That list kept its token (READ
     *   from source). Buttons are now stripped too, in getFeedShelf's `buttons` argument to [getFeed].
     *   "ONE EXTRA GATEWAY FETCH PER TRACK AT PLAY TIME" - only on a media-state MISS. A hit
     *   (loadMedia's preferCache arm) never reaches loadTrack, so the token baked into that entry's
     *   streamables is used however old it is (READ).
     *   "A STALE TOKEN IS THE CAUSE" - the opening of this note, and of the 1151 work - IS UNCONFIRMED.
     *   Measured on 1151 2026-10-27: Maria and Baby Beluga skipped from Library -> Tracks across
     *   force-stops and played for good once the long-press sheet rewrote their media-state entries.
     *   That pins the fault to the saved entry, not to which field in it. And on Deezer a 320 rung
     *   sends NO token (DeezerMedia.getMediaUrl posts the track id alone to the relay); only the 128
     *   and MP3_MISC rungs send it, so a 320 user meets a stale token only after a step-down or on an
     *   MP3_MISC-only entry. A stored Playable verdict is an equal candidate. The temporary
     *   GladixPlayback lines (removed after the 1153 capture) settle which; until
     *   they do, do not cite this block as proof that the token was the cause.
     *   [UPDATED 2026-10-27, 1152 capture] THEY DID, FOR FALLBACK-GRAFTED SONGS: a hit's stale token
     *   at the 128 rung got an unrecognised answer and the ladder skipped without substituting; the
     *   safety net's fresh load substituted. The fix is extension-side - DeezerTrackClient checks a
     *   token's age where it is sent (createStreamableForQuality) - so this strip stays, and the hit
     *   still serves the entry's token. The answer body is unobserved, and Maria was not in that capture.
     */
    private fun Track.withoutStreamToken(): Track =
        if (extras["TRACK_TOKEN"].isNullOrEmpty()) this
        else copy(extras = extras - "TRACK_TOKEN")

    private fun EchoMediaItem.itemWithoutStreamToken(): EchoMediaItem =
        (this as? Track)?.withoutStreamToken() ?: this

    // [2026-12-05] THE SAME STRIP AT WRITE TIME, for savingFeed: exactly what getFeedShelf strips on read (a declared list, and the
    // tracks in Shelf.Item / Lists.Items / Lists.Tracks), so what any reader gets is unchanged; the file just no longer carries a
    // token nothing reads. Track pages ("-tracks") and Lyrics are not stripped on read, so not here either. Why: a liked list
    // was saved twice per Library load (declared list and page) with its tokens (Crashlytics db925213, 192 MB TV).
    @PublishedApi
    internal fun Feed.Buttons?.buttonsForFeedCache(): Feed.Buttons? =
        this?.customTrackList?.let { list -> copy(customTrackList = list.map { it.withoutStreamToken() }) } ?: this

    @PublishedApi
    internal fun Any.shelfForFeedCache(): Any = when (this) {
        is Shelf.Item -> copy(media = media.itemWithoutStreamToken())
        is Shelf.Lists.Items -> copy(list = list.map { it.itemWithoutStreamToken() })
        is Shelf.Lists.Tracks -> copy(list = list.map { it.withoutStreamToken() })
        is Shelf.Category if feed != null -> copy(extras = extras + (OPENS_PAGE to "1"))
        else -> this
    }

    // [2026-12-30] Only in saved copies: this row opened a page, which is not saved with it (categoryFeed).
    private const val OPENS_PAGE = "gladix_opens_page"

    // [2026-11-19] [extensions]: passed by FeedFragment, HomeFragment, LibraryFragment and SearchFragment, so a restored row whose
    // own page is not cached can still be opened (categoryFeed). Null (getFeed, for media pages): such rows keep a null feed as before.
    suspend fun getFeedShelf(
        app: App, extensionId: String, feedId: String, extensions: ExtensionLoader? = null,
    ): Result<Feed<Shelf>> = runCatching {
        getFeed<Shelf>(
            app, extensionId, feedId,
            buttons = { b ->
                b?.customTrackList?.let { list -> b.copy(customTrackList = list.map { it.withoutStreamToken() }) } ?: b
            }
        ) { shelf ->
            when (shelf) {
                is Shelf.Item -> shelf.copy(media = shelf.media.itemWithoutStreamToken())
                is Shelf.Category -> shelf.copy(
                    feed = categoryFeed(app, extensionId, shelf, extensions), extras = shelf.extras - OPENS_PAGE
                )

                is Shelf.Lists.Categories -> shelf.copy(
                    list = shelf.list.map {
                        it.copy(feed = categoryFeed(app, extensionId, it, extensions))
                    },
                    more = getFeedShelf(app, extensionId, shelf.id, extensions).getOrNull()
                )

                is Shelf.Lists.Items -> shelf.copy(
                    list = shelf.list.map { it.itemWithoutStreamToken() },
                    more = getFeedShelf(app, extensionId, shelf.id, extensions).getOrNull()
                )

                is Shelf.Lists.Tracks -> shelf.copy(
                    list = shelf.list.map { it.withoutStreamToken() },
                    more = getFeedShelf(app, extensionId, shelf.id, extensions).getOrNull()
                )
            }
        }
    }

    /**
     * [2026-11-19] A RESTORED ROW'S FEED. Shelf.Category.feed is @Transient, so the cache never stores it: a row gets one back only
     * from its own cached page, and without it FeedType.toFeedType drew it as a Header and isMarkedFolder dropped it from the
     * folders-first group and the shared folder sort (seen on 1183: most subfolders of a cached OpenGonic folder page were large
     * untappable text). Now, with no cached page:
     * - a tracks-on-tap row (OpenGonic's folders and "All songs") opens by its id, through TracksOnTap's folderAlbum and
     *   loadFolderFeed, as "Go to folder" does. Loaded only when the page is opened, and cached then by the page's own loader.
     *   Its first tab only: OpenGonic's folder pages have none (Feed(listOf()), OpenGonic's record, 2026-11-19).
     * - an Offline folder row (gladix_folder only) cannot be opened by id: its id is the folder's name (FileNode.toShelf), and
     *   OfflineExtension.loadFeed(album) builds an album page. It stays a card and opens a page saying it is not loaded yet; the
     *   parent page's live load gives it a real feed.
     * Every other row keeps a null feed, as before.
     * [CORRECTED 2026-12-30] Not a row that opened a page when it was saved ([OPENS_PAGE], a row of its own only, not one in a carousel):
     * it stays a card too, as the Offline folder does. Unified's "Saved" on Library > All was a heading until the live page came in, and
     * the rows under it moved (1220). Copies saved before this have no mark, so they show it once more.
     */
    private suspend fun categoryFeed(
        app: App, extensionId: String, row: Shelf.Category, extensions: ExtensionLoader?,
    ): Feed<Shelf>? = getFeedShelf(app, extensionId, row.id, extensions).getOrNull() ?: when {
        extensions == null -> null
        row.hasTracksOnTap() -> Feed<Shelf>(listOf()) { _ ->
            val live = loadFolderFeed(extensions, extensionId, folderAlbum(row.id, row.title, row.extras[EXTENSION_ID]))
                ?: throw NotFound("feed-$extensionId-${row.id}")
            live.getPagedData(live.tabs.firstOrNull())
        }

        row.extras[GLADIX_FOLDER] == "1" || row.extras[OPENS_PAGE] == "1" -> Feed<Shelf>(listOf()) { _ ->
            throw IllegalStateException(app.context.getString(R.string.folder_not_loaded_yet))
        }

        else -> null
    }


    // FEED STUFF

    // `buttons` is applied to the stored Feed.Buttons on READ, alongside `transform` for page items -
    // see the [CORRECTED 2026-10-27] note at withoutStreamToken for why page items alone were not enough.
    suspend inline fun <reified T : Any> getFeed(
        app: App, extensionId: String, feedId: String,
        crossinline buttons: (Feed.Buttons?) -> Feed.Buttons? = { it },
        crossinline transform: suspend (T) -> T,
    ): Feed<T> {
        val fileCache = app.awaitFileCache()
        val tabId = "feed-$extensionId-$feedId"
        val tabs = fileCache.getData<List<Tab>>(tabId).getOrThrow()
        // [2026-12-09] A SAVED FEED WITH NO SAVED FIRST PAGE IS A MISS. Seen on 1200 (Dec 9): OpenGonic folder pages showed an
        // error card, "Cache not found for feed-opengonic-dir:al-2517-null-null". savingFeed used to write the tabs entry when it
        // was built and the buttons entry when a tab was asked for, but a page only once it had loaded, so an open whose first
        // page never finished (Back, a failed load) left tabs and buttons with no page. This read then succeeded, because pages
        // are read only when shown, so categoryFeed's getOrNull() handed a restored folder row a feed that could only read the
        // disk, and its live branch (loadFolderFeed) never ran; every later open re-saved tabs and buttons and failed again.
        // Possible since categoryFeed began reusing saved pages (eaffe105, Nov 19). savingFeed now writes tabs last; this check
        // covers copies already on devices. One tab's first page is enough (the screen may only ever have shown that tab), and a
        // feed with no tabs is read as the null tab, as getPagedData(null) does. Every reader (getFeedShelf and its rows,
        // getTracks, getLyricsFeed, the fragments' cached lambdas) gets a failed read, which FeedData treats as no saved copy.
        // On IO, as getData's own lookup (its ANR note).
        val firstPageSaved = withContext(Dispatchers.IO) {
            tabs.ifEmpty { listOf(null) }.any { fileCache.get("$tabId-${it?.id}-null") != null }
        }
        if (!firstPageSaved) throw NotFound("$tabId-${tabs.firstOrNull()?.id}-null")
        return Feed(tabs) { tab ->
            val id = "$tabId-${tab?.id}"
            val (storedButtons, bg) = fileCache.getData<Pair<Feed.Buttons?, ImageHolder?>>(id)
                .getOrThrow()
            PagedData.Continuous { token ->
                val id = "$id-$token"
                val page = fileCache.getData<Page<T>>(id).getOrThrow()
                page.copy(page.data.map { transform(it) })
            }.toFeedData(buttons(storedButtons), bg)
        }
    }

    suspend inline fun <reified T : Any> savingFeed(
        app: App, extension: Extension<*>, feedId: String, feed: Feed<T>,
    ): Feed<T> {
        val fileCache = app.awaitFileCache()
        val tabId = "feed-${extension.id}-$feedId"
        return Feed(feed.tabs) { tab ->
            val data = runCatching {
                feed.getPagedData(tab)
            }.getOrElse {
                throw it.toAppExceptionChecked(extension)
            }
            // [2026-11-27] A sorted or searched load of a tab that sorts itself (ExtSortedTab.kt) is NOT saved: the key below has no
            // sort or query in it, so it would replace the tab's saved first page (on every search pause), and the next cold open
            // would draw the last search before the real list. Only the default load is saved. Errors in its pages reach the
            // screen through PagedSource.transform, as on any page.
            if (tab?.extras?.isExtParamLoad() == true) return@Feed data
            val (pagedData, buttons, bg) = data
            val id = "$tabId-${tab?.id}"
            // [2026-12-05] Saved without stream tokens (buttonsForFeedCache, shelfForFeedCache); the live feed keeps them.
            // [2026-12-09] FIRST PAGE, THEN BUTTONS, THEN TABS, and only once that page has loaded and saved: the tabs entry is
            // what getFeed reads first, so it is written last and a partial copy reads as a miss. The 1200 report and the old
            // order are in getFeed's note. Tabs are rewritten on each tab's first page, as they were on every savingFeed.
            PagedData.Continuous { token ->
                val page = runCatching {
                    pagedData.loadPage(token)
                }.getOrElse {
                    throw it.toAppExceptionChecked(extension)
                }
                val pageId = "$id-$token"
                @Suppress("UNCHECKED_CAST")
                val saved = fileCache.putData(pageId, page.copy(page.data.map { it.shelfForFeedCache() as T })).isSuccess
                if (token == null && saved && fileCache.putData(id, Pair(buttons.buttonsForFeedCache(), bg)).isSuccess)
                    fileCache.putData(tabId, feed.tabs)
                page
            }.toFeedData(buttons, bg)
        }
    }

}