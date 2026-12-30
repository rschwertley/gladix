package dev.brahmkshatriya.echo.playback.listener

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import dev.brahmkshatriya.echo.BuildConfig
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionBackgroundPause
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getIf
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.isClient
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.UNIFIED_ID
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLiveStream
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.extensionIdOrNull
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.Answer
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.Candidate
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.Kind
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.MatchRun
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.Seed
import dev.brahmkshatriya.echo.playback.listener.RadioVersions.isStandIn
import java.io.File
import java.io.InterruptedIOException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * ENDLESS-QUEUE FALLBACK: when the playing extension's radio has nothing useful left, ask Last.fm for
 * similar tracks and map them back through the extension's own search.
 * [CORRECTED 2026-12-06] NOT LAST.FM ANY MORE: Last.fm refuses all three calls this used (track.getSimilar,
 * artist.getTopTracks, artist.getSimilar) for non-Pro accounts since 2026-12-01. The sources are now, in order (the
 * user's decision, after the 2026-12-05 probe of the free sources): Tidal (similar tracks or artist radio, app-only
 * client credentials), Deezer's public API (artist radio and related artists; skipped when Deezer is the playing
 * extension, whose own radio already came back empty from the same data), ListenBrainz Labs similar artists (artist
 * id from MusicBrainz), and a local fill from the extension's own search. The order, the stop rule and the shared
 * deadline live in RadioSourceChain; the sources and the matching are here. "Ask Last.fm" below means "ask the
 * sources" from this date; the rest of this note is unchanged.
 *
 * ⚠️ EXTENSION-AGNOSTIC BY CONSTRUCTION, DEEZER-MOTIVATED BY EVIDENCE. Nothing here is Deezer-specific —
 * the trigger reads the post-dedup append, the mapping goes through the common SearchFeedClient — but
 * Deezer is the extension with the reproducible failure and the only one this is known to help.
 * [CORRECTED 2026-12-06] One step is Deezer-specific now: DeezerIsrcMatcher. Its note says why.
 * Reach as measured 2026-09-09: REACHED by four extensions — Deezer (motivating case), Offline
 * (deliberately excluded, see below), Unified (delegates to sub-extensions), YouTube Music (implements
 * RadioClient but currently throws upstream: ytmkt requires `musicQueueRenderer` at a watchNext tab index
 * YouTube no longer populates). HELPS one. Spotify untestable for unrelated reasons; Combine unknown.
 * Reach is not a design goal for this pass and should not be designed toward.
 *
 * THE FAILURE IT EXISTS FOR, verified on device: "Underwater" by The Frogmen (1961 surf instrumental).
 * Deezer's track radio returns only that same recording, twice, under two album ids; artist radio and
 * album radio return the same; "Similar artists" is populated for The Beatles and EMPTY for The Frogmen,
 * so it fails for exactly the artists that need it. Deezer's own app has the same failure, so there is no
 * Deezer behaviour to copy. Last.fm's track.getSimilar for that track returns Soul Surfer / Johnny
 * Fortune, Fiberglass Jungle / The Crossfires, Intoxica and Surfs Up / The Original Surfaris, Surfer's
 * Cry / The Torquays, Mr. Moto / The Belairs — all genuine 1960s surf instrumentals, five of six present
 * in Deezer's catalogue when searched by artist + title.
 * [2026-12-06] Tidal's similar tracks for it (PC probe, 2026-12-05): The Gamblers, The Centurians, The Fireballs, The
 * Astronauts, The Revels, also all surf instrumentals.
 *
 * ⚠️ DEFERRED, NOT REJECTED — AUTO-RESUME AFTER A LATE APPEND. The lookup runs while the last track is
 * still playing. If it outlives that track, STATE_ENDED fires, PlayerEventListener settles playWhenReady,
 * and the append then lands into a PAUSED queue — the user presses play once. Resuming automatically is
 * the obvious completion and the mechanism exists (tvDriveRadio's seekToNextMediaItem + play).
 * IT IS DEFERRED ON PURPOSE, PENDING ONE SPECIFIC OPEN BUG: cold-start autoplay, whose finding is that
 * "a real play request is arriving and its source is unidentified", with ShufflePlayer.play() /
 * setPlayWhenReady(true) named as the only app-reachable universal gate. Adding a NEW app-initiated play()
 * now would put another candidate into exactly the set that investigation is trying to narrow — and the
 * queue parked at ENDED is already what converts a phantom play into audible playback.
 * REVISIT WHEN THAT ITEM CLOSES. It is a small change and the cost of waiting is one button press in a
 * rare case; the cost of not waiting is a harder diagnosis on an open bug.
 * [CORRECTED 2026-11-06] THE SOURCE WAS FOUND, SO THIS NOTE AND THE STATUS NOTE BELOW ARE OUT OF DATE. The play request came from our
 * own UI: the play/pause checkbox's saved state replayed when the activity was recreated, and its listener pressed play. See
 * PlayerFragment.configurePlayerControls. Reproduced with "Don't keep activities", and gone on 1170 with that state no longer saved.
 * "Every app-side initiator was accounted for" below was wrong: this one was missed. The August reports were never captured, so
 * that they were this same cause is inferred. The deferral's stated reason, not adding a candidate to an unidentified source, no
 * longer holds; whether to build the auto-resume is a separate decision, not taken here.
 * [CORRECTED 2026-11-06, the same day] RELEASED, BY USER DECISION, AND THE DEFERRAL BELOW IS OVER. The phantom play was its only recorded
 * reason (this note, b214fec8). Built as LateAppendResume, phone only, with its conditions there. "The user presses play once" also
 * undersold the wait: that press restarted the finished song, fixed at ShufflePlayer.leaveEnded. Read from source, not on a device.
 *
 * ⚠⚠ [STATUS 2026-09-23] THAT ITEM DID NOT CLOSE, AND IT IS NOT WAITING ON ANYONE EITHER -
 * IT WAS SET DOWN DELIBERATELY AT THE TIME. The decision taken then was: move on unless it becomes
 * an issue again. THE REASONING IS RECORDED HERE BECAUSE THE RECORD KEPT THE INSTRUCTION AND LOST
 * THE DECISION - the symptom is intermittent and phone-only, and capturing it means deliberately
 * triggering cold start after cold start until it happens, which at the observed rate is near
 * impossible. It has not been seen in over a month (last ~August 2026).
 * SO THIS IS A CLOSED QUESTION, NOT A QUEUED TASK. Do not read "revisit when that item closes"
 * above as waiting on a capture somebody will take.
 * ⚠️ WHAT THE INVESTIGATION ESTABLISHED, kept because it is the part worth having if the
 * symptom returns:
 *   - both prior fixes verified intact - the SHOW_NOTIFICATION_FOR_IDLE_PLAYER constant at NEVER,
 *     and PlayerEventListener's wasPlaying gate on the buffering-watchdog retry;
 *   - NOTHING IN THE COLD-START PATH SHOULD PLAY - every app-side initiator was accounted for;
 *   - and yet A REAL PLAY REQUEST ARRIVES, from a source that was never identified.
 * That last line is the finding. If it comes back, start there rather than re-deriving it.
 * ⚠️ ONE SUSPECT WAS SUBTRACTED AFTERWARDS: PlayerCallback.onPlaybackResumption reads as
 * declining a play during a cold-start load and does not - media3 plays anyway on the failure arm
 * (see the note there). That removes a candidate; it does not name one.
 * ⚠️ WHAT THIS DOES TO THE DEFERRAL ABOVE, STATED RATHER THAN DECIDED: that reason is about
 * not adding a candidate to a set an ACTIVE investigation is narrowing, and there is no active
 * investigation. The reason is therefore weaker - but not void, because the play-request source
 * was never identified, so a new app-initiated play() would make a recurrence harder to diagnose.
 * THE DEFERRAL IS LEFT AS IS, deliberately. This note is what to re-read if it is ever picked up,
 * not a signal that it now can be.
 *
 * ⚠️ THIS IS A FALLBACK, NOT A REPLACEMENT. It does not run on the normal path, does not replace the
 * extension's radio, and does not guarantee a match. The final rung is still the queue ending cleanly —
 * which since 2026-09-09 is a settled state (PlayerEventListener pauses at STATE_ENDED) rather than a
 * stuck one.
 * [2026-12-06] The last rung before that is now the local fill: the seed artist's and the seed album's songs from the
 * extension's own search. When every source answers empty, Result.allEmpty is true and PlayerRadio remembers the seed
 * (its empty-seed memory) instead of restarting the station on every queue change.
 */
object RadioFallback {

    // ⚠️ NOT AN ARCHITECTURAL FIRST, AND I INITIALLY THOUGHT IT WAS. The app already makes direct
    // third-party calls outside any extension: ExceptionUtils.getPasteLink (paste.rs),
    // AddViewModel.getExtensionList, and AppUpdater (GitHub releases). All three construct a BARE
    // `OkHttpClient()` per call site with DEFAULT timeouts — connect/read/write 10s and, critically,
    // callTimeout = 0, i.e. NO OVERALL BOUND. That pattern is not safe to copy onto the playback path:
    // this project has already had a third-party extension's non-cancellable blocking I/O wedge a mutex
    // and hang every browse node. So this client sets an explicit callTimeout, and the call is ALSO
    // wrapped in withTimeout — two independent ceilings, the same belt-and-braces shape as
    // StreamableLoader's withTimeout(30_000) sitting outside DeezerApi's own socket timeouts.
    // [2026-12-06] Every source's request goes through it (http), Tidal's, Deezer's and MetaBrainz's alike.
    private val client by lazy {
        OkHttpClient.Builder()
            .callTimeout(CALL_TIMEOUT_S, TimeUnit.SECONDS)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true }

    private const val CALL_TIMEOUT_S = 5L
    private const val OUTER_TIMEOUT_MS = 6_000L

    // [2026-12-06] MetaBrainz asks every client for a User-Agent naming the application and a contact; Tidal and Deezer
    // get the same one. The repo URL is the contact, as on the 2026-12-05 probes.
    private val USER_AGENT = "Gladix/${BuildConfig.VERSION_NAME} ( https://github.com/rschwertley/gladix )"

    // How many catalogue matches to append. Kept small: the point is to keep the queue alive, not to build a station.
    private const val MAX_APPEND = 6

    // [2026-12-06] A song source asks for more when it has fewer candidates than this, twice MAX_APPEND because not every
    // candidate is in the playing catalogue (Tidal: similar tracks, then artist radio; Deezer: artist radio, then
    // related artists' top tracks).
    private const val ENOUGH = 2 * MAX_APPEND

    // Hard ceiling on EXTENSION SEARCHES per exhausted station. Each search is a network round trip AND —
    // until the non-gesture search signal lands — a write into the user's server-side search history, so
    // this is the number that bounds the pollution, not MAX_APPEND. Since 2026-09-11 SIMILAR_LIMIT is 25,
    // so this DOES bite: at most 15 of the 25 shuffled candidates are ever searched, which is precisely
    // what keeps the bigger pool free — more to draw from, no more work done. It is also what bounds the
    // timeout worst case: 15 x ~300ms lands under SEARCH_BUDGET_MS with room for one slow outlier.
    // [CORRECTED 2026-11-21] "Until the non-gesture search signal lands - a write into the user's server-side search history" is
    // out of date: the signal landed in 1c15f7f3 (2026-09-10). searchOne passes isUserInitiated = false, and DeezerSearchClient's
    // loadSearchFeed writes history only when isUserInitiated is true. For Deezer (and Unified over Deezer) this now bounds network
    // round trips and the time budget only; an extension that does not override the two-argument form still writes (SearchFeedClient's
    // "BEST-EFFORT ACROSS EXTENSIONS" note).
    // [CORRECTED 2026-12-06] SIMILAR_LIMIT is gone with Last.fm. The cap is now per source in RadioSourceChain's order (each source's
    // matcher run searches at most this many candidates), so a station that reaches the local fill can search up to four times this,
    // all inside TOTAL_BUDGET_MS. DeezerIsrcMatcher's ISRC lookups count against it too.
    // [2026-12-06] 20, was 15: Tidal answers 20 names (Tidal.NAMES_MAX), and with SEARCH_PARALLEL the 20 fit in the time 15 took.
    private const val MAX_SEARCHES = 20

    // [2026-12-06] Searches in flight at once in SearchMatcher, the one knob for it. Measured serial on OpenGonic: 30 searches in
    // ~12 s (RADIOFB 2026-12-06), so about 0.4 s each; three at a time is an estimate, not measured on any device. IF A TV
    // STALLS OR RUNS OUT OF MEMORY during a station's fallback (192 MB heap; the Dec 5 Fire TV ANR, Crashlytics db925213, came
    // from asking Deezer for a whole playlist at once), SET THIS TO 1: that is the serial loop as it was before.
    // [CORRECTED 2026-12-07] Not set to 1 after the 1198 phone crashes, which this note would have called for. Those native
    // aborts (tombstone_01) came from OpenGonic's search itself: a per-song regex over a ~124k-song index, three at once.
    // OpenGonic has fixed that (patterns compiled once, a plain word scan, cancellable). 3 stays, guarded instead by the
    // overrun rule (STUCK_GRACE_MS): a search that outlives its timeout stops the chain.
    private const val SEARCH_PARALLEL = 3

    // [2026-12-07] How long SearchMatcher.match may return AFTER its own timeout before the extension counts as stuck
    // (MatchRun.stuck). About four of the ~0.4 s OpenGonic searches measured serially (RADIOFB 2026-12-06): a search that
    // was merely in progress when the timeout fired finishes well inside it; one doing blocking work that ignores
    // cancellation does not. An estimate, not measured on any device.
    private const val STUCK_GRACE_MS = 1_500L

    // [2026-11-21] Search tab ids searchOne treats as the tracks tab, compared ignoring case. See the note there.
    private val TRACKS_TAB_IDS = listOf("track", "tracks", "songs")

    // [2026-11-12] At most this many parts of a multi-artist name are looked up after the full name.
    // [2026-12-06] Used by the Tidal, Deezer and MusicBrainz artist lookups (Seed.lookupArtists), no longer by Last.fm.
    private const val MAX_SPLIT_LOOKUPS = 2

    // Wall clock for the SEARCH LOOP ONLY — deliberately not wrapping the Last.fm fetch, which carries its
    // own OUTER_TIMEOUT_MS. Two bounded phases rather than one bound over both: a slow fetch can no longer
    // eat the entire budget and leave nothing for the searches that actually produce the append.
    // [2026-12-06] Now one per matcher run, so one per source; each source's own requests carry OUTER_TIMEOUT_MS.
    private const val SEARCH_BUDGET_MS = 6_000L

    /**
     * [2026-11-12] ONE DEADLINE FOR THE WHOLE FALLBACK, so its songs land inside LateAppendResume's window. The fallback starts
     * when the LAST song starts (PlayerRadio.onMediaItemTransition -> startRadio / topUpQueue), and the phone's auto-resume
     * plays an append only within LateAppendResume.WINDOW_MS of that song ENDING. So songs come too late when the fallback
     * takes longer than the time left in the song plus the window, which happens with a short last song or a seek to near its
     * end. The full-name lookup and its search, the path that existed before, take at most OUTER_TIMEOUT_MS + SEARCH_BUDGET_MS
     * (12 s) and always fit. The name parts and the top tracks (2026-11-12) could take that to ~36 s; this caps every step
     * after the first fetch to what is left, and a step with under MIN_STEP_MS left is not started (logged reason=budget).
     * Window less 6 s: the station's own generation runs before the fallback (inference: not measured), and the append and
     * the resume take a moment. Capping was chosen over lengthening the window, which would leave LateAppendResume's guards
     * (sleep timer, user commands, casting, the audio check) as they are but let music start longer after it stopped.
     * [2026-12-06] Kept as is for the new sources: RadioSourceChain.run takes it as its one deadline. Estimated (inference, from
     * the probe's timings): Tidal ~1.5 s with its pacing, Deezer ISRC lookups ~1 s, searches up to SEARCH_BUDGET_MS a source.
     */
    private const val TOTAL_BUDGET_MS = LateAppendResume.WINDOW_MS - 6_000L
    private const val MIN_STEP_MS = 1_000L

    // [2026-12-06] Kept back from TOTAL_BUDGET_MS for the local fill, the last source (RadioSourceChain.reserveForLastMs), so the
    // outside sources stop by ~10 s and the fill always runs. Its two searches (artist, album) run together (SEARCH_PARALLEL);
    // 4 s is about ten of the ~0.4 s OpenGonic searches measured serially, so it is an estimate with room, not a measurement.
    private const val LOCAL_RESERVE_MS = 4_000L

    // ⚠️ EXCLUDED BY IDENTITY, NOT BY CAPABILITY — AND THE CAPABILITY TEST WOULD NOT CATCH IT.
    // OfflineExtension implements BOTH RadioClient and SearchFeedClient, and its radio is a real local
    // feature (loadTracks(radio) pulls same-artist songs plus library.songList.shuffled().take(25)), so it
    // CAN produce a thin append and WOULD reach this code. Two independent reasons it must not:
    //   1. IT CANNOT HELP. A Last.fm match can only map to something already in the local library, which
    //      that shuffle already covers. There is nothing for the lookup to add.
    //   2. IT WOULD BE WRONG EVEN IF IT HELPED. A network request made on behalf of the offline extension
    //      is wrong regardless of outcome — the user may be deliberately offline, which the
    //      connectivity-veto work already treats as a first-class state rather than an error.
    // The exclusion is a correctness boundary, not an optimisation. Do not "generalise" it away.
    // [2026-12-06] Both reasons hold for every new source, the local fill included (reason 1: Offline's own radio is
    // already a same-artist local fill).
    private const val OFFLINE_ID = "echo-offline"

    /** [2026-12-06] The matched tracks, and whether every source answered and none had anything (see RadioSourceChain). */
    // [2026-12-24] cutShort: a failure, a 429 or the budget stopped it before it had enough songs (RadioSourceChain.Outcome), or it
    // never ran. The default covers the early returns in similarTracks: nothing found and not proven empty.
    class Result(
        val tracks: List<Track>, val allEmpty: Boolean, val cutShort: Boolean = tracks.isEmpty() && !allEmpty,
    )

    // [2026-12-06] THE NO-STATION BRIDGE'S ELIGIBILITY (PlayerRadio.noStationBridge, and the Start radio row through
    // Cached's showRadio). The user's rules: a song only (no podcast, video or live stream), never Offline, and under
    // Unified only a song carrying a sub-extension stamp. An unstamped Unified song is the restore case that
    // ResumptionUtils.restamped ends quietly with isRadioSupported = false on purpose, and Unified's own items throw
    // NotSupported("Radio") (UnifiedExtension.radio); both stay quiet. Direct play (not through Unified) is the main
    // path: there the owner is simply the extension itself.
    internal fun isNoStationSeed(extensionId: String, seed: Track): Boolean {
        if (seed.type != Track.Type.Song && seed.type != Track.Type.VideoSong) return false
        if (seed.isLiveStream) return false
        if (extensionId == OFFLINE_ID) return false
        if (extensionId != UNIFIED_ID) return true
        val stamp = seed.extras.extensionIdOrNull ?: return false
        return stamp != UNIFIED_ID && stamp != OFFLINE_ID
    }

    // The extension that answers "does this song have radio": the extension itself on direct play, the stamped
    // sub-extension under Unified. Null when the seed is not eligible (above) or the sub-extension is not loaded.
    internal suspend fun noStationOwner(extension: Extension<*>, seed: Track): Extension<*>? {
        if (!isNoStationSeed(extension.id, seed)) return null
        if (extension.id != UNIFIED_ID) return extension
        val unified = extension.instance.value().getOrNull() as? UnifiedExtension ?: return null
        val stamp = seed.extras.extensionIdOrNull ?: return null
        return unified.extensions().find { it.id == stamp }
    }

    // No RadioClient at all on the owning extension. A RadioClient whose song says isRadioSupported = false is a
    // deliberate opt-out and is NOT this case (Deezer's smarttracklist songs, for one).
    // @PublishedApi because Cached.loadMedia, a public inline function, calls it for showRadio; a plain internal
    // function cannot be called from there ("Public-API inline function cannot access non-public-API function").
    @PublishedApi
    internal suspend fun hasNoRadio(extension: Extension<*>, seed: Track): Boolean {
        val owner = noStationOwner(extension, seed) ?: return false
        return !owner.isClient<RadioClient>()
    }

    // ClientException.NotSupported as the extension threw it, or wrapped by get() into AppException.NotSupported
    // (AppException.toAppException). Sign-in and network failures are other types, so they never match.
    internal fun isNotSupported(failure: Throwable): Boolean =
        failure.anyCause { it is ClientException.NotSupported || it is AppException.NotSupported }

    // [2026-12-24] THE EXTENSION REFUSED THIS SONG (the user's design; Crashlytics df7fd516, 1201: radio() threw
    // IllegalArgumentException for a song it cannot start a station from, and the queue ended there). Decided by type alone,
    // never by an extension's name or its message.
    // EXACT CLASSES, NOT `is`: SerializationException and NumberFormatException are IllegalArgumentExceptions, and
    // CancellationException is an IllegalStateException, as some HTTP clients' status errors are. None of those is a refusal.
    // EVERY NODE OF THE CHAIN MUST BE ONE (AppException.Other is only our own wrapper), so a network, timeout, sign-in,
    // cancellation or parse error wrapped in one of these stays what it was.
    // NOT java.lang.Exception or RuntimeException: extensions also throw those, with no cause, for a server error or an
    // expired session (our own DeezerApi.callApi does), and nothing but the text would tell them apart.
    private val REFUSAL_TYPES = setOf<Class<*>>(
        IllegalArgumentException::class.java,
        IllegalStateException::class.java,
        UnsupportedOperationException::class.java,
    )

    internal fun isRefusal(failure: Throwable): Boolean =
        !failure.anyCause { it !is AppException.Other && it.javaClass !in REFUSAL_TYPES }

    private val answers = RadioSourceChain.AnswerCache()

    /**
     * Returns catalogue tracks to append, or an empty list. NEVER throws except on cancellation.
     *
     * @param extension the extension that owns the PLAYING item — not whatever the UI is browsing.
     *   PlayerRadio resolves this from player.currentMediaItem, so this inherits the right one by
     *   sitting where it does; do not reach for ExtensionLoader's "current" extension, which tracks
     *   BROWSING and would search the wrong catalogue.
     * @param kind [2026-12-06] ARTIST for a station built from an artist (PlayerRadio.stationKindOf), else TRACK.
     * @param trigger [2026-12-06] Why PlayerRadio.play called: "thin" (PlayerRadio.isThin) or "weak" (RadioShaping.isWeak).
     *   Printed as RADIOFB trigger=. PlayerRadio.throwBridge passes "throw", PlayerRadio.noStationBridge "nostation",
     *   PlayerRadio.refusalBridge "refused".
     * @param context [2026-12-07] For the crash-loop marker (RESCUE_MARKER_PREFS).
     * @param silentFlow [2026-12-24] App.silentThrowFlow, recorded and never shown: for [reportClosed] only.
     */
    internal suspend fun similarTracks(
        context: Context, silentFlow: MutableSharedFlow<Throwable>, extension: Extension<*>, seed: Track,
        kind: Kind = Kind.TRACK, trigger: String = "thin",
    ): Result {
        // [2026-12-30] RadioMatch.once: no source knows "Neil Diamond/Neil Diamond".
        val artist = seed.artists.firstOrNull()?.name?.let(RadioMatch::once)?.trim().orEmpty()
        val title = seed.title.trim()
        val started = System.currentTimeMillis()
        // [2026-11-15] See searchOne's preferTab.
        val preferTab = if (extension.id == UNIFIED_ID) seed.extras.extensionIdOrNull else null

        // [2026-12-06] RADIOFB replaces the LASTFM line (user-approved): one line per station that reaches the sources.
        // seed= keeps the artist readable on its own (the LASTFM line broke artist= out of q= after "Unknown - Doug The
        // Jitterbug" read as a coverage problem for an hour), src= names the sources that added songs, reason= the
        // terminal cause (RadioSourceChain.Outcome), cand=/searched=/matched= the shape across all sources, tidal= whether
        // Tidal answered (off: no credentials in this build). The old reading guide still applies to the counts:
        //   cand=25 searched=12 matched=6 — full bridge;  searched=15 matched=3 — the search cap with a poor hit-rate;
        //   reason=failed — a source failed and nothing matched, so the empty-seed memory does NOT record it.
        fun log(out: RadioSourceChain.Outcome?, reason: String = out?.reason ?: "-") = Log.d(
            "GladixRadio",
            "RADIOFB seed=\"$artist - $title\" ext=${extension.id} kind=${kind.name.lowercase()} trigger=$trigger " +
                "src=${out?.source ?: "none"} reason=$reason cand=${out?.candidates ?: 0} " +
                "searched=${out?.searched ?: 0} matched=${out?.tracks?.size ?: 0} " +
                "ms=${System.currentTimeMillis() - started} tidal=${out?.tidal ?: "-"}"
        )

        if (extension.id == OFFLINE_ID) return Result(emptyList(), allEmpty = false)
        // [2026-12-07] The fallback is a background call: none while this extension is paused (ExtensionBackgroundPause).
        // Not empty: allEmpty = false, so nothing is remembered and the next station tries again.
        if (ExtensionBackgroundPause.isPaused(extension.id)) return Result(emptyList(), allEmpty = false)
        // Nothing can be looked up without both, so nothing more can be tried for this seed: empty, not failed.
        if (artist.isEmpty() || title.isEmpty()) { log(null, "no-seed-fields"); return Result(emptyList(), allEmpty = true) }

        val chainSeed = Seed(
            artist = artist, title = title, isrc = seed.isrc?.trim()?.takeIf { it.isNotEmpty() },
            album = seed.album?.title?.trim()?.takeIf { it.isNotEmpty() },
            recordingKey = "${title.strip()}\u0000${artist.lowercase()}", kind = kind,
            lookupArtists = listOf(artist) + splitArtist(artist),
        )
        val isDeezer = extension.id == ExtensionLoader.DEEZER_ID
        // The user's decision: skip Deezer's public API when Deezer plays, directly or through Unified. The fallback runs
        // only after Deezer's own radio came back empty, and the public artist radio is the same data (The Frogmen were
        // empty in both on the 2026-12-05 probe).
        val deezerPlays = isDeezer || preferTab == ExtensionLoader.DEEZER_ID
        val sources = RadioSourceChain.order(Tidal, DeezerPublic, ListenBrainz, LocalFill, deezerPlays)
        val search = SearchMatcher(extension, preferTab, title)
        val matcher = if (isDeezer) DeezerIsrcMatcher(search) else search
        // [2026-12-27] Stand-ins (RadioVersions) do not fill the MAX_APPEND places, so the chain goes on to its next source for real
        // versions. They are handed over last: appendDeduped skips them, and its caller plays them only when there is nothing else.
        val standIns = mutableListOf<Track>()
        val realVersions = RadioSourceChain.Matcher { candidates, want, budgetMs ->
            val run = matcher.match(candidates, want, budgetMs)
            val (skipped, kept) = run.matched.partition { it.isStandIn() }
            standIns += skipped
            MatchRun(kept, run.searched, run.failed, run.noSearchClient, run.stuck)
        }
        // [2026-12-07] CRASH-LOOP MARKER (the user's decision). The 1198 OpenGonic aborts killed the process mid-fallback, and
        // the next launch restored the same one-song queue and ran the same fallback again (PlayerRadio.startRadio ->
        // loadPlaylist -> play -> isThin). So: this extension + seed is written before the sources run and cleared when they
        // finish, cancellation included. A process that dies in between leaves it set, and the next fallback for the SAME
        // extension + seed is skipped once, clearing it. commit(), not apply(): an abort never runs apply's write.
        // The cost of a normal kill (swipe away, low memory) mid-fallback is the same skip: this station then plays its own
        // tracks only for that seed, because the caller's claimFallback was already spent. [CORRECTED 2026-12-07] Below API
        // 30 only; from API 30 a normal kill costs nothing (see the exit check below). allEmpty = false, so the
        // empty-seed memory never records a skip as a proven zero. Callers run one at a time (PlayerRadio.rescueInFlight).
        val markerValue = "${extension.id}\u0000${chainSeed.recordingKey}"
        val markerPrefs = context.getSharedPreferences(RESCUE_MARKER_PREFS, Context.MODE_PRIVATE)
        // [2026-12-07] ONLY AFTER A REAL CRASH (the user's decision): the marker also keeps the pid that wrote it, and on API 30+
        // the skip happens only if that process's exit was a crash (lastExitWasCrash). A swipe-away or low-memory kill
        // mid-fallback then costs nothing: the marker is overwritten and the fallback runs. Below API 30 there is no exit
        // record, so any leftover marker still skips once, as first built.
        val skip = withContext(Dispatchers.IO) {
            val leftover = markerPrefs.getString(RESCUE_MARKER_KEY, null) == markerValue
            val writer = markerPrefs.getInt(RESCUE_MARKER_PID_KEY, 0)
            if (leftover && lastExitWasCrash(context, writer)) {
                markerPrefs.edit().remove(RESCUE_MARKER_KEY).remove(RESCUE_MARKER_PID_KEY).commit()
                true
            } else {
                markerPrefs.edit().putString(RESCUE_MARKER_KEY, markerValue)
                    .putInt(RESCUE_MARKER_PID_KEY, Process.myPid()).commit()
                false
            }
        }
        if (skip) return Result(emptyList(), allEmpty = false)
        val out = try {
            RadioSourceChain(sources, answers, minStepMs = MIN_STEP_MS, reserveForLastMs = LOCAL_RESERVE_MS)
                .run(chainSeed, realVersions, MAX_APPEND, TOTAL_BUDGET_MS)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { markerPrefs.edit().remove(RESCUE_MARKER_KEY).commit() }
        }
        log(out)
        (matcher as? DeezerIsrcMatcher)?.endRun()
        reportClosed(context, silentFlow)
        return Result(out.tracks + standIns.distinctBy { it.id }, out.allEmpty && standIns.isEmpty(), out.cutShort)
    }

    /**
     * [2026-12-24] ONE CRASHLYTICS REPORT WHEN DEEZER'S PUBLIC API IS SWITCHED OFF (the user's decision), for both uses, since
     * both close through DeezerPublic. Once per app version per install: the version is kept in noBackupFilesDir, so a backup
     * restored on another phone does not silence that phone. Written before the report is sent, so it can be lost, never doubled.
     * Through App.silentThrowFlow: recorded like every other report, with no message on screen. App.init's filters go by
     * exception type, and this one has its own type and no cause, so none of them takes it (read 2026-12-24).
     */
    private suspend fun reportClosed(context: Context, silentFlow: MutableSharedFlow<Throwable>) {
        val why = DeezerPublic.closedWhy ?: return
        if (closedReported) return
        closedReported = true
        withContext(NonCancellable + Dispatchers.IO) {
            val first = runCatching {
                val marker = File(context.noBackupFilesDir, CLOSED_REPORT_FILE)
                val version = BuildConfig.VERSION_CODE.toString()
                val isNew = !marker.exists() || marker.readText() != version
                if (isNew) marker.writeText(version)
                isNew
            }.getOrDefault(false)
            if (first) silentFlow.tryEmit(DeezerPublicApiClosedException(why))
        }
    }

    @Volatile
    private var closedReported = false
    private const val CLOSED_REPORT_FILE = "deezer_public_closed_reported"

    /** [2026-12-24] [why] is a status, an error code or "unreachable" only: no address and no song. */
    class DeezerPublicApiClosedException(why: String) : Exception("Deezer's public API is closed: $why")

    // [2026-12-07] The crash-loop marker's own file, kept out of the user's settings (and so out of any settings export).
    private const val RESCUE_MARKER_PREFS = "radio_rescue_marker"
    private const val RESCUE_MARKER_KEY = "in_flight"
    private const val RESCUE_MARKER_PID_KEY = "pid"

    /**
     * [2026-12-07] Whether the process [pid] that left the crash-loop marker ended in a crash: CRASH_NATIVE (a native abort,
     * the 1198 OpenGonic case), CRASH (an uncaught JVM exception) or SIGNALED (killed by a signal; the 1198 aborts that
     * found the crash mutex already held were recorded as this, with no tombstone). True below API 30, which has no exit
     * record (the marker's first behaviour). False when the record for that pid is missing: a normal kill is the likelier
     * reading (inference), and missing the skip only costs one repeat of the old behaviour, which the marker then catches.
     * The same pid as this process means the marker is this process's own, not a leftover.
     */
    private fun lastExitWasCrash(context: Context, pid: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        if (pid == 0 || pid == Process.myPid()) return false
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val exit = runCatching { manager.getHistoricalProcessExitReasons(context.packageName, pid, 1).firstOrNull() }
            .getOrNull() ?: return false
        return exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            exit.reason == ApplicationExitInfo.REASON_CRASH ||
            exit.reason == ApplicationExitInfo.REASON_SIGNALED
    }

    /**
     * [2026-11-12] The parts of a multi-artist name, for the lookups after the full name: split on "; ", " / ", " feat. ",
     * " ft. " and " featuring ", then each piece on ", " and " & " (the user's order), case-insensitive, trimmed, without
     * repeats or the full name itself, at most MAX_SPLIT_LOOKUPS. Empty for a single name.
     */
    private fun splitArtist(full: String): List<String> {
        fun splitOn(separators: List<String>, parts: List<String>) = separators.fold(parts) { acc, sep ->
            acc.flatMap { it.split(sep, ignoreCase = true) }
        }
        val first = splitOn(listOf("; ", " / ", " feat. ", " ft. ", " featuring "), listOf(full))
        return splitOn(listOf(", ", " & "), first)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(full, ignoreCase = true) }
            .distinctBy { it.lowercase() }
            .take(MAX_SPLIT_LOOKUPS)
    }

    // ── HTTP, shared by the sources ──────────────────────────────────────────────────────────────────────────────

    private class Http(val code: Int, val body: String)

    /** A 429 (or MusicBrainz's 503, its rate limiter): the source answers RateLimited and the chain moves on. */
    private class RateLimitedException : Exception()

    /** [2026-12-24] A 2xx from Deezer's public API that is not a JSON object. See DeezerPublic.onUnreachableRun. */
    private class UnreadableReplyException : Exception()

    private suspend fun http(
        url: String, budgetMs: Long, headers: Map<String, String> = emptyMap(), form: Map<String, String>? = null,
    ): Http = withTimeout(minOf(OUTER_TIMEOUT_MS, budgetMs).coerceAtLeast(1L)) {
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url(url).header("User-Agent", USER_AGENT)
            headers.forEach { (k, v) -> builder.header(k, v) }
            if (form != null) builder.post(FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build())
            client.newCall(builder.build()).execute().use { r -> Http(r.code, r.body.string()) }
        }
    }

    // ⚠️ DETECT HTML BEFORE DESERIALISING. Last.fm can serve an error page, a rate-limit page
    // or a maintenance page — with a 200 as easily as a 5xx — and a JSON decode on that throws
    // a PARSE exception, not a network one. Two precedents, one of them in this tree:
    //   • AddViewModel.getExtensionList crashed on HTML when the marketplace URL 404'd after a
    //     repo rename; the fix was exactly this, detect HTML before deserialisation.
    //   • a "Failed to parse JSON: no available server" report whose key read
    //     extension_id: echo-offline sent an investigation after an extension that had made no
    //     network call at all.
    // [2026-12-06] Kept for every source: any of them can sit behind a CDN error page.
    private fun parse(body: String): JsonElement {
        check(!body.trimStart().startsWith("<")) { "HTML, not JSON" }
        return json.parseToJsonElement(body)
    }

    /** Every source's fetch runs inside this: a source answers, it never throws (cancellation aside). */
    private suspend fun guarded(block: suspend () -> Answer): Answer = try {
        block()
    } catch (e: TimeoutCancellationException) {
        // Before CancellationException, which it extends: a request's own timeout is a failed source, not a cancelled
        // station. (The Last.fm fetches let it through as a cancellation; nothing above them caught it.)
        Answer.Failed("timeout")
    } catch (e: CancellationException) {
        throw e
    } catch (e: RateLimitedException) {
        Answer.RateLimited
    } catch (e: Throwable) {
        Answer.Failed(e.javaClass.simpleName)
    }

    private fun String.enc() = URLEncoder.encode(this, "UTF-8")

    private fun JsonElement?.obj() = this as? JsonObject
    private fun JsonElement?.str(): String? =
        (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.takeIf { it.isNotBlank() }

    /** JSON:API `data`, which is an object or an array. */
    private fun JsonElement?.objects(): List<JsonObject> = when (this) {
        is JsonArray -> mapNotNull { it as? JsonObject }
        is JsonObject -> listOf(this)
        else -> emptyList()
    }

    private fun isSeed(c: Candidate, seed: Seed) =
        (c.isrc != null && c.isrc.equals(seed.isrc, ignoreCase = true)) ||
            (c.title != null && c.title.strip() == seed.title.strip() && c.artist.strip() == seed.artist.strip())

    private fun songsOrEmpty(list: List<Candidate>, seed: Seed): Answer {
        val kept = list.filterNot { isSeed(it, seed) }.distinctBy { "${it.artist.strip()}\u0000${it.title?.strip()}" }
        return if (kept.isEmpty()) Answer.Empty else Answer.Songs(kept)
    }

    // ── 1. Tidal ─────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * [2026-12-06] TIDAL, FIRST (the user's decision): the only source on the 2026-12-05 probe that answered all three
     * seeds at song level, The Frogmen included, in 92-310 ms a call. App-only token (client credentials,
     * BuildConfig.TIDAL_CLIENT_ID / _SECRET), no user login.
     * TRACK stations: the seed on Tidal (by ISRC, else by search), its similar tracks, then the seed artist's radio when
     * they are fewer than ENOUGH. ARTIST stations: the artist's radio, then similar artists' tracks. One more call names
     * them all (artist, title, ISRC).
     * ⚠️ RATE: the probe drew a 429 (Retry-After: 4) from about 6 uncached calls in a burst, and none from 30 calls at
     * 2 a second, so calls are spaced PACE_MS apart. A 429 is never waited out: the station moves to the next source
     * (the user's decision). Unknown, not measured: whether the limit counts per token, per client id or per address. If
     * it is per client id, every Gladix user shares it, which is what the answer cache is for.
     * ⚠️ UNPROBED: `tracks?filter[isrc]=` is in the published spec (2026.12.04.1) but was not called on the probe. Any
     * non-success answer falls back to the search, which was probed.
     */
    private object Tidal : RadioSourceChain.Source {
        override val name = RadioSourceChain.TIDAL
        override val enabled get() = BuildConfig.TIDAL_CLIENT_ID.isNotBlank() && BuildConfig.TIDAL_CLIENT_SECRET.isNotBlank()

        private const val API = "https://openapi.tidal.com/v2"
        private const val PACE_MS = 500L
        private const val NAMES_MAX = 20
        private const val SIMILAR_ARTISTS = 3
        private const val TRACKS_PER_ARTIST = 5

        private val pace = Mutex()
        private var lastCall = 0L

        // The token lasts expires_in (14400 s on the probe); renewed 5 minutes early. In memory only.
        @Volatile private var token: String? = null
        @Volatile private var tokenUntil = 0L

        private suspend fun token(deadline: Long): String {
            token?.takeIf { System.currentTimeMillis() < tokenUntil }?.let { return it }
            val r = http(
                "https://auth.tidal.com/v1/oauth2/token", deadline - System.currentTimeMillis(),
                mapOf("Authorization" to Credentials.basic(BuildConfig.TIDAL_CLIENT_ID, BuildConfig.TIDAL_CLIENT_SECRET)),
                form = mapOf("grant_type" to "client_credentials"),
            )
            if (r.code == 429) throw RateLimitedException()
            check(r.code in 200..299) { "token ${r.code}" }
            val o = parse(r.body).obj()
            val t = o?.get("access_token").str() ?: error("no token")
            val seconds = o?.get("expires_in").str()?.toLongOrNull() ?: 3600L
            token = t
            tokenUntil = System.currentTimeMillis() + (seconds - 300).coerceAtLeast(60) * 1000
            return t
        }

        /** One paced call. Null for a 4xx other than 401/429 (nothing there); a throw for everything that is a failure. */
        private suspend fun api(path: String, params: List<Pair<String, String>>, deadline: Long): JsonObject? {
            val tok = token(deadline)
            pace.withLock {
                val wait = lastCall + PACE_MS - System.currentTimeMillis()
                if (wait > 0) delay(wait)
                lastCall = System.currentTimeMillis()
            }
            val query = (listOf("countryCode" to "US") + params).joinToString("&") { (k, v) -> "${k.enc()}=${v.enc()}" }
            val r = http(
                "$API/$path?$query", deadline - System.currentTimeMillis(),
                mapOf("Authorization" to "Bearer $tok", "Accept" to "application/vnd.api+json"),
            )
            if (r.code == 429) throw RateLimitedException()
            if (r.code == 401) { token = null; error("401") }
            if (r.code in 400..499) return null
            check(r.code in 200..299) { "tidal ${r.code}" }
            return parse(r.body).obj()
        }

        private suspend fun relIds(path: String, deadline: Long, type: String, vararg extra: Pair<String, String>) =
            api(path, extra.toList(), deadline)?.get("data").objects()
                .filter { it["type"].str() == type }.mapNotNull { it["id"].str() }

        private fun included(root: JsonObject) =
            root["included"].objects().associateBy { it["type"].str() to it["id"].str() }

        private fun nameOf(o: JsonObject?) = o?.get("attributes").obj()?.let { it["name"].str() ?: it["title"].str() }

        private suspend fun searchIds(query: String, kind: String, deadline: Long): Pair<List<String>, JsonObject?> {
            val root = api("searchResults", listOf("filter[query]" to query, "include" to kind), deadline)
                ?: return emptyList<String>() to null
            val top = root["data"].objects().firstOrNull()
            val ids = top?.get("relationships").obj()?.get(kind).obj()?.get("data").objects().mapNotNull { it["id"].str() }
            return ids.orEmpty() to root
        }

        private suspend fun seedTrack(seed: Seed, deadline: Long): Pair<String, String?>? {
            seed.isrc?.let { isrc ->
                val first = api("tracks", listOf("filter[isrc]" to isrc, "include" to "artists"), deadline)
                    ?.get("data").objects().firstOrNull()
                val id = first?.get("id").str()
                if (id != null) return id to first?.artistIds()?.firstOrNull()
            }
            val (ids, _) = searchIds("${seed.artist} ${seed.title}", "tracks", deadline)
            return ids.firstOrNull()?.let { it to null }
        }

        private fun JsonObject.artistIds() =
            get("relationships").obj()?.get("artists").obj()?.get("data").objects().mapNotNull { it["id"].str() }

        private suspend fun artistId(seed: Seed, deadline: Long): String? {
            for (name in seed.lookupArtists) {
                val (ids, root) = searchIds(name, "artists", deadline)
                if (ids.isEmpty() || root == null) continue
                val inc = included(root)
                return ids.firstOrNull { nameOf(inc["artists" to it]).equals(name, ignoreCase = true) } ?: ids.first()
            }
            return null
        }

        // Radio answers one playlist; its songs are that playlist's items (probe).
        private suspend fun radioItems(artistId: String, deadline: Long): List<String> {
            val playlist = relIds("artists/$artistId/relationships/radio", deadline, "playlists").firstOrNull()
                ?: return emptyList()
            return relIds("playlists/$playlist/relationships/items", deadline, "tracks")
        }

        private suspend fun similarArtistsTracks(artistId: String, deadline: Long): List<String> =
            relIds("artists/$artistId/relationships/similarArtists", deadline, "artists").take(SIMILAR_ARTISTS)
                .flatMap { relIds("artists/$it/relationships/tracks", deadline, "tracks", "collapseBy" to "FINGERPRINT").take(TRACKS_PER_ARTIST) }

        // Relationship rows carry ids only; one GET /tracks?filter[id]= names them, artists included (probe's with_artists).
        private suspend fun names(ids: List<String>, deadline: Long): List<Candidate> {
            if (ids.isEmpty()) return emptyList()
            val root = api("tracks", listOf("filter[id]" to ids.joinToString(","), "include" to "artists"), deadline)
                ?: return emptyList()
            val inc = included(root)
            val byId = root["data"].objects().associateBy { it["id"].str() }
            return ids.mapNotNull { id ->
                val t = byId[id] ?: return@mapNotNull null
                val attrs = t["attributes"].obj()
                val title = attrs?.get("title").str() ?: return@mapNotNull null
                val artist = t.artistIds().firstOrNull()?.let { nameOf(inc["artists" to it]) } ?: return@mapNotNull null
                Candidate(artist, title, isrc = attrs?.get("isrc").str())
            }
        }

        override suspend fun fetch(seed: Seed, budgetMs: Long): Answer = guarded {
            val deadline = System.currentTimeMillis() + budgetMs
            val ids = when (seed.kind) {
                Kind.TRACK -> {
                    val (trackId, trackArtistId) = seedTrack(seed, deadline) ?: (null to null)
                    val similar = trackId?.let { relIds("tracks/$it/relationships/similarTracks", deadline, "tracks") }.orEmpty()
                    if (similar.size >= ENOUGH) similar
                    else similar + (trackArtistId ?: artistId(seed, deadline))?.let { radioItems(it, deadline) }.orEmpty()
                }
                Kind.ARTIST -> {
                    val seedArtistId = artistId(seed, deadline) ?: return@guarded Answer.Empty
                    val radio = radioItems(seedArtistId, deadline)
                    if (radio.size >= ENOUGH) radio else radio + similarArtistsTracks(seedArtistId, deadline)
                }
            }
            songsOrEmpty(names(ids.distinct().take(NAMES_MAX), deadline), seed)
        }
    }

    // ── 2. Deezer's public API ───────────────────────────────────────────────────────────────────────────────────

    /**
     * [2026-12-06] DEEZER'S PUBLIC API, SECOND: no key, 190-400 ms a call on the probe, good on Doc Watson and the Beach
     * Boys, empty for The Frogmen, and no public song-level radio (track/{id}/radio answers error 600). So it is
     * artist-level for every station kind: the seed artist's radio, then related artists' top tracks when that is short.
     * Skipped when Deezer plays (similarTracks). No rate headers on any response; Akamai bot-manager cookies on all of
     * them, so heavy use from one address may be challenged rather than throttled. The answer cache keeps repeat
     * stations off it. Error code 4 is Deezer's quota error, read as a 429.
     * Also DeezerIsrcMatcher's ISRC lookup (trackByIsrc).
     * [2026-12-24] USED WHILE IT WORKS, THEN SWITCHED OFF (the user's decision). Deezer staff said on Dec 19 that access without a
     * login would end in January 2027, and have since said only that they are reviewing it: likely, not confirmed. See [closed].
     * Not replaced with the user's own Deezer account: this step runs for songs from other extensions.
     */
    private object DeezerPublic : RadioSourceChain.Source {
        override val name = "deezer"
        private const val API = "https://api.deezer.com"
        private const val RELATED = 3
        private const val TOP_PER_ARTIST = 10

        /**
         * [2026-12-24] Deezer has said access is closed: a 401, a 403, or error 200 or 300 in the reply. Nothing asks it again until
         * the app restarts, neither this source nor DeezerIsrcMatcher. In memory only, so access that comes back is found.
         * Error 200 was seen on 2026-12-24 ("An active access token must be used", asking for /user/me with no login); 300 is
         * Deezer's documented code for an invalid token, not seen. Everything else stays a one-off failure: a timeout, a 429 or
         * quota error 4, a 5xx, any other error code; 800 is "no data".
         * [2026-12-24, later] Also a 404 or 410 (a missing song is a 200 with code 800), and [onUnreachableRun]. Holds the reason,
         * which RadioFallback.reportClosed sends once.
         */
        @Volatile
        var closedWhy: String? = null
            private set
        val closed get() = closedWhy != null
        override val enabled get() = !closed

        @Synchronized
        private fun markClosed(why: String) {
            if (closedWhy == null) closedWhy = why
        }

        private fun close(why: String): Nothing {
            markClosed(why)
            error("deezer closed: $why")
        }

        // [2026-12-24] Replies that prove the API still works, "no data" included. A cached answer is not one.
        private val good = AtomicInteger()
        val goodAnswers get() = good.get()
        private val unreachableRuns = AtomicInteger()
        private const val UNREACHABLE_RUNS_TO_CLOSE = 3

        /**
         * [2026-12-24] A radio run where every ISRC lookup failed on DNS, a timeout or an unreadable reply while Deezer's own search
         * answered (DeezerIsrcMatcher.endRun). Three in a row close it: an API whose address is gone never sends a status. One good
         * answer to either use resets the count; a 429 or any other failure neither counts nor resets. In memory only.
         * FOR THE LOOKUP ONLY. The similar-songs step runs for other extensions, whose own search says nothing about the way to
         * Deezer (a server at home answers with no internet at all). Closing still stops both.
         * ⚠️ NOT PROOF THAT DEEZER CLOSED IT: an ad blocker or DNS filter that blocks api.deezer.com alone, or a Deezer proxy, which
         * the search uses and these lookups do not, gives the same pattern on one phone. Hence "unreachable" in the report.
         */
        fun onUnreachableRun() {
            if (unreachableRuns.incrementAndGet() >= UNREACHABLE_RUNS_TO_CLOSE)
                markClosed("unreachable in $UNREACHABLE_RUNS_TO_CLOSE radio runs in a row")
        }

        /** The JSON object, or null for Deezer's "no data" (800). Throws on every other error. */
        suspend fun call(path: String, budgetMs: Long): JsonObject? {
            check(!closed) { "deezer closed" }
            val r = http("$API/$path", budgetMs)
            if (r.code == 429) throw RateLimitedException()
            if (r.code in CLOSED_STATUS) close("HTTP ${r.code}")
            check(r.code in 200..299) { "deezer ${r.code}" }
            val o = runCatching { parse(r.body).obj() }.getOrNull() ?: throw UnreadableReplyException()
            val err = o["error"].obj() ?: return o.also { onGoodAnswer() }
            return when (err["code"].str()) {
                "4" -> throw RateLimitedException()
                "800" -> { onGoodAnswer(); null }
                "200", "300" -> close("error ${err["code"].str()}")
                else -> error("deezer error ${err["code"].str()}")
            }
        }

        private val CLOSED_STATUS = setOf(401, 403, 404, 410)

        private fun onGoodAnswer() {
            good.incrementAndGet()
            unreachableRuns.set(0)
        }

        private fun songs(o: JsonObject?) = o?.get("data").objects().mapNotNull { t ->
            val title = t["title"].str() ?: return@mapNotNull null
            val artist = t["artist"].obj()?.get("name").str() ?: return@mapNotNull null
            Candidate(artist, title)
        }

        private suspend fun artistId(seed: Seed, deadline: Long): String? {
            seed.isrc?.let { isrc ->
                call("track/isrc:${isrc.enc()}", deadline - System.currentTimeMillis())
                    ?.get("artist").obj()?.get("id").str()?.let { return it }
            }
            for (name in seed.lookupArtists) {
                val hits = call("search/artist?q=${name.enc()}&limit=5", deadline - System.currentTimeMillis())
                    ?.get("data").objects()
                if (hits.isEmpty()) continue
                return (hits.firstOrNull { it["name"].str().equals(name, ignoreCase = true) } ?: hits.first())["id"].str()
            }
            return null
        }

        override suspend fun fetch(seed: Seed, budgetMs: Long): Answer = guarded {
            val deadline = System.currentTimeMillis() + budgetMs
            fun left() = deadline - System.currentTimeMillis()
            val id = artistId(seed, deadline) ?: return@guarded Answer.Empty
            val radio = songs(call("artist/$id/radio?limit=50", left()))
            val list = if (radio.size >= ENOUGH) radio else radio +
                call("artist/$id/related?limit=$RELATED", left())?.get("data").objects()
                    .mapNotNull { it["id"].str() }.take(RELATED)
                    .flatMap { songs(call("artist/$it/top?limit=$TOP_PER_ARTIST", left())) }
            songsOrEmpty(list, seed)
        }

        sealed interface IsrcHit {
            class Found(val track: Track) : IsrcHit
            data object Missing : IsrcHit
            /** [unreachable] [2026-12-24]: DNS, a network timeout or an unreadable reply. See onUnreachableRun. */
            class Failed(val unreachable: Boolean) : IsrcHit
        }

        // Per-ISRC answers for 24 h, Missing included, so repeat stations re-ask Deezer nothing (its bot protection).
        private val isrcCache = object : LinkedHashMap<String, Pair<Long, IsrcHit>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, IsrcHit>>) = size > 300
        }

        suspend fun trackByIsrc(isrc: String, budgetMs: Long): IsrcHit {
            val key = isrc.uppercase()
            synchronized(isrcCache) {
                isrcCache[key]?.let { (at, hit) ->
                    if (System.currentTimeMillis() - at < 24 * 60 * 60 * 1000L) return hit
                    isrcCache.remove(key)
                }
            }
            val hit = try {
                val o = call("track/isrc:${key.enc()}", budgetMs)
                if (o == null || o["readable"].str() == "false") IsrcHit.Missing else toTrack(o) ?: IsrcHit.Missing
            } catch (e: TimeoutCancellationException) {
                // The station's own budget ran out, which says nothing about Deezer. A network timeout is an InterruptedIOException.
                IsrcHit.Failed(unreachable = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                IsrcHit.Failed(e is UnknownHostException || e is InterruptedIOException || e is UnreadableReplyException)
            }
            if (hit !is IsrcHit.Failed) synchronized(isrcCache) { isrcCache[key] = System.currentTimeMillis() to hit }
            return hit
        }

        // Only what the queue row shows. Everything else (token, FALLBACK_ID, file sizes) comes from the Deezer
        // extension's own loadTrack re-fetch: see DeezerIsrcMatcher.
        private fun toTrack(o: JsonObject): IsrcHit? {
            val id = o["id"].str() ?: return null
            val title = o["title"].str() ?: return null
            val artist = o["artist"].obj()
            val album = o["album"].obj()
            val cover = (album?.get("cover_xl") ?: album?.get("cover_big")).str()?.toImageHolder()
            return IsrcHit.Found(
                Track(
                    id = id, title = title, cover = cover,
                    artists = listOfNotNull(artist?.let { a ->
                        // [2026-12-07] A Deezer artist (this track is queued under the Deezer extension): no Save row,
                        // as DeezerParser.toArtist and every other Deezer artist.
                        a["id"].str()?.let { aid -> a["name"].str()?.let { Artist(aid, it, isSaveable = false) } }
                    }),
                    album = album?.let { a -> a["id"].str()?.let { aid -> Album(aid, a["title"].str().orEmpty(), cover = cover) } },
                    duration = o["duration"].str()?.toLongOrNull()?.times(1000),
                    isrc = o["isrc"].str(),
                )
            )
        }
    }

    // ── 3. ListenBrainz Labs ─────────────────────────────────────────────────────────────────────────────────────

    /**
     * [2026-12-06] LISTENBRAINZ LABS SIMILAR ARTISTS, THIRD: no token, and on the probe it found The Frogmen's
     * neighbours (Dick Dale, The Surfaris, The Chantays) where Deezer had none. It names ARTISTS ONLY: its song
     * endpoints need a user token (401 on the probe), so each artist's songs come from the playing extension's search
     * (Candidate with no title, perArtist songs each).
     * The artist id comes from MusicBrainz: recording:"<song>" AND artist:"<artist>", no album (an album filter gave 0
     * hits whenever the catalogue's copy is on a compilation), and the id most hits share (the name's top hit was the
     * wrong band for The Frogmen). MusicBrainz allows 1 request a second and answers 503 past it; read as a 429.
     */
    private object ListenBrainz : RadioSourceChain.Source {
        override val name = "lb"
        private const val ALGORITHM =
            "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30"
        private const val ARTISTS = 8
        private const val PER_ARTIST = 2
        private const val MB_PACE_MS = 1_100L

        private val mbPace = Mutex()
        private var lastMb = 0L

        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

        private suspend fun artistMbid(seed: Seed, deadline: Long): String? {
            for (name in seed.lookupArtists) {
                mbPace.withLock {
                    val wait = lastMb + MB_PACE_MS - System.currentTimeMillis()
                    if (wait > 0) delay(wait)
                    lastMb = System.currentTimeMillis()
                }
                val query = "recording:\"${esc(seed.title)}\" AND artist:\"${esc(name)}\""
                val r = http(
                    "https://musicbrainz.org/ws/2/recording/?query=${query.enc()}&fmt=json&limit=10",
                    deadline - System.currentTimeMillis(), mapOf("Accept" to "application/json"),
                )
                if (r.code == 503 || r.code == 429) throw RateLimitedException()
                check(r.code in 200..299) { "musicbrainz ${r.code}" }
                val ids = parse(r.body).obj()?.get("recordings").objects().mapNotNull { rec ->
                    rec["artist-credit"].objects().firstOrNull()?.get("artist").obj()?.get("id").str()
                }
                if (ids.isNotEmpty()) return ids.groupingBy { it }.eachCount().maxBy { it.value }.key
            }
            return null
        }

        override suspend fun fetch(seed: Seed, budgetMs: Long): Answer = guarded {
            val deadline = System.currentTimeMillis() + budgetMs
            val mbid = artistMbid(seed, deadline) ?: return@guarded Answer.Empty
            val r = http(
                "https://labs.api.listenbrainz.org/similar-artists/json?artist_mbids=$mbid&algorithm=$ALGORITHM",
                deadline - System.currentTimeMillis(), mapOf("Accept" to "application/json"),
            )
            if (r.code == 429 || r.code == 503) throw RateLimitedException()
            check(r.code in 200..299) { "listenbrainz ${r.code}" }
            // Labs answers a list of {type, data: [...]} or a bare list of rows (probe's lb_rows).
            val rows = (parse(r.body) as? JsonArray).orEmpty().flatMap { el ->
                val o = el.obj() ?: return@flatMap emptyList()
                (o["data"] as? JsonArray)?.mapNotNull { it.obj() } ?: listOf(o)
            }
            val names = rows.mapNotNull { it["name"].str() ?: it["artist_name"].str() }
                .filterNot { n -> seed.lookupArtists.any { it.equals(n, ignoreCase = true) } }
                .distinctBy { it.lowercase() }.take(ARTISTS)
            if (names.isEmpty()) Answer.Empty
            else Answer.Songs(names.map { Candidate(it, null, perArtist = PER_ARTIST) })
        }
    }

    // ── 4. Local fill ────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * [2026-12-06] LOCAL FILL, LAST, so a station does not end on one song when every outside source is empty (the user's
     * decision). The seed artist's songs, then the seed album's, through the playing extension's own search, the seed
     * song itself left out; appendDeduped leaves out what is already queued. The same for every extension that reaches
     * here (Deezer, OpenGonic, Unified through the seed's own tab); Offline never does. No request of its own, so never
     * cached and never failed: a zero here is a proven zero unless a search threw.
     */
    private object LocalFill : RadioSourceChain.Source {
        override val name = "local"
        override val cacheable = false
        override suspend fun fetch(seed: Seed, budgetMs: Long): Answer = Answer.Songs(
            listOfNotNull(
                Candidate(seed.artist, null, perArtist = MAX_APPEND),
                seed.album?.let { Candidate(seed.artist, null, album = it, perArtist = MAX_APPEND) },
            )
        )
    }

    // ── Matching into the playing extension ──────────────────────────────────────────────────────────────────────

    /**
     * [2026-11-12] THE SEARCH LOOP, as it ran inline in similarTracks: candidates in the order given (the caller shuffles),
     * at most MAX_SEARCHES searches inside SEARCH_BUDGET_MS, stopping at [want] matches. The notes below are the loop's own.
     * [2026-12-06] Now a RadioSourceChain.Matcher, run once per source. Two additions: a song candidate is also accepted on an
     * equal ISRC anywhere on the first result page, and an artist candidate (title null: ListenBrainz, the local fill) takes
     * up to perArtist of that artist's songs from the page, shuffled, the seed song left out. A search that throws marks the
     * run failed, so a zero from a network failure is never remembered as an empty seed.
     */
    private class SearchMatcher(
        private val extension: Extension<*>, private val preferTab: String?, private val seedTitle: String,
    ) : RadioSourceChain.Matcher {
        /** [2026-12-24] A search in this run came back without an error, songs or not. See DeezerPublic.onUnreachableRun. */
        @Volatile
        var answered = false
            private set

        override suspend fun match(candidates: List<Candidate>, want: Int, budgetMs: Long): MatchRun {
            if (!extension.isClient<SearchFeedClient>()) return MatchRun(emptyList(), 0, failed = false, noSearchClient = true)
            val matched = mutableListOf<Track>()
            var searched = 0
            var threw = false
            // ⚠⚠ THE PARTIAL APPEND IS THE FIX. THE CAP ALONE WOULD HAVE CHANGED NOTHING.
            // Before this, the whole mapping ran inside one all-or-nothing bound: if the budget expired after
            // five of six matches, withTimeout threw, the result was discarded and NOTHING WAS APPENDED — five
            // successful catalogue searches thrown away because the sixth was slow. Only collecting into an outer
            // list and returning whatever is in it makes a timeout degrade instead of erase.
            // withTimeoutOrNull, not withTimeout, for the same reason: the block's value is discarded and the
            // ACCUMULATED list is what is returned.
            //
            // ⚠⚠ THE BUDGET ASSUMES THE EXTENSION'S SEARCH IS CANCELLABLE, AND FOR THREE OF THE FOUR
            // EXTENSIONS THAT REACH HERE WE CANNOT KNOW THAT. Kotlin cancellation is COOPERATIVE: withTimeoutOrNull
            // marks the coroutine cancelled and throws at the next SUSPENSION POINT. A third-party searchFeed doing
            // non-interruptible blocking I/O has no suspension point, so the timeout DOES NOT RETURN EARLY — this
            // call sits until that I/O completes on its own.
            // ⚠️ BUT IT IS A LEAK, NOT A WEDGE, AND THE DIFFERENCE IS STRUCTURAL — checked rather than assumed:
            //   • NO LOCK IS HELD. Nothing on this path takes a mutex, so a stuck search blocks no other caller.
            //     [2026-12-06] Tidal's and MusicBrainz's pacing mutexes are held only across a delay, never a search.
            //   • PLAYBACK IS UNAFFECTED. This runs in a scope.launch off the player's critical path; the current
            //     track keeps playing and the append simply never arrives.
            //   • IT CANNOT REPEAT PER STATION. claimFallback is spent BEFORE this call.
            //   • THE COST IS ONE PARKED COROUTINE AND ONE Dispatchers.IO THREAD (getIf wraps in withContext(IO))
            //     per exhausted station, until the extension returns. Bounded by stations, not unbounded.
            // If a wedge is ever observed instead, the thing that changed is that something on this path started
            // holding a lock — look there first, not at the budget.
            // [2026-12-07] Timed so a search that outlives the timeout can be told apart from one that was merely running
            // when it fired (MatchRun.stuck, STUCK_GRACE_MS). withTimeoutOrNull cannot return before a blocking call does
            // (see the note above), so the overrun past timeoutMs is how long the last search ignored cancellation.
            val timeoutMs = minOf(SEARCH_BUDGET_MS, budgetMs).coerceAtLeast(1L)
            val matchStarted = System.currentTimeMillis()
            val completed = withTimeoutOrNull(timeoutMs) {
                // The shuffle happens in RadioSourceChain.run, BEFORE take(MAX_SEARCHES), so the cap selects a different
                // subset on every run rather than always the same prefix. Same pattern as DeezerRadioClient.loadTracks'
                // randomTracksFromSongs: a sampled pool, re-sampled on every load. Shuffling discards the source's
                // similarity order; accepted, variety between plays is worth more than a ranking the user cannot see.
                // [2026-12-06] SEARCH_PARALLEL searches at a time, in candidate order; each chunk's results are taken in that
                // order, so a timeout still keeps every finished chunk. Was one at a time: 30 searches filled 14 s on
                // OpenGonic (RADIOFB 2026-12-06), and the local fill never got its turn.
                for (chunk in candidates.take(MAX_SEARCHES).chunked(SEARCH_PARALLEL)) {
                    if (matched.size >= want) break
                    val pages = coroutineScope {
                        chunk.map { c ->
                            async {
                                // [2026-12-06] RadioMatch.query: no "The", "&"/"and" or version suffix. See RadioMatch.
                                val query = when {
                                    c.title != null -> RadioMatch.query(c.artist, c.title)
                                    c.album != null -> "${RadioMatch.query(c.artist, null)} ${c.album}"
                                    else -> RadioMatch.query(c.artist, null)
                                }
                                extension.getIf<SearchFeedClient, List<Track>> { searchOne(query, preferTab) }
                                    .getOrElse { if (it is CancellationException) throw it; threw = true; null }
                                    .also { if (it != null) answered = true }
                            }
                        }.awaitAll()
                    }
                    searched += chunk.size
                    for ((c, found) in chunk.zip(pages)) {
                        if (found == null || matched.size >= want) continue
                        fun fresh(t: Track) = matched.none { it.id == t.id }
                        if (c.title != null) {
                            // [2026-12-06] The first result whose keys equal the candidate's, anywhere on the page, not only the
                            // first result: still an exact compare (see matches), and the ISRC check already reads the page.
                            val hit = found.firstOrNull { t -> c.isrc != null && t.isrc.equals(c.isrc, ignoreCase = true) }
                                // [2026-12-27] A real version before a stand-in: the title keys drop "(Re-Recorded)", so both match.
                                ?: found.filter { matches(it, c) }.let { hits -> hits.firstOrNull { !it.isStandIn() } ?: hits.firstOrNull() }
                            if (hit != null && fresh(hit)) matched += hit
                        } else {
                            matched += found.filter { t ->
                                RadioMatch.sameArtist(c.artist, t.artists.map { it.name }) &&
                                    (c.album == null || t.album?.title?.strip() == c.album.strip()) &&
                                    // [2026-12-06] RadioMatch.dedupTitleKey, as PlayerRadio's `ta:` key: "Don't Worry Baby
                                    // - Live at the Cow Palace" and "[Mono]" are the seed too. Was strip() ("( ... )" only).
                                    RadioMatch.dedupTitleKey(t.title) != RadioMatch.dedupTitleKey(seedTitle) && fresh(t)
                            }.shuffled()
                                // [2026-12-27] Stand-ins last, so the version kept below is a real one when there is one.
                                .sortedBy { it.isStandIn() }
                                // [2026-12-06] One version of each song, so the picks are distinct songs (the user's
                                // decision): a library with ~50 versions of one song filled the 6 with versions that
                                // appendDeduped then dropped. Same key as PlayerRadio's `ta:` key, after the shuffle so the
                                // version kept is random; songs already matched in this run count as taken.
                                .distinctBy { songKey(it) }
                                .filter { t -> matched.none { songKey(it) == songKey(t) } }
                                .take(minOf(c.perArtist, want - matched.size))
                        }
                    }
                }
                true
            }
            val overrunMs = System.currentTimeMillis() - matchStarted - timeoutMs
            val stuck = completed == null && overrunMs > STUCK_GRACE_MS
            // [2026-12-07] Counted toward the extension's background pause (ExtensionBackgroundPause: 2 in 10 min).
            if (stuck) ExtensionBackgroundPause.onStuck(extension.id)
            return MatchRun(
                matched.take(want), searched, failed = completed == null || (threw && matched.isEmpty()),
                stuck = stuck,
            )
        }
    }

    /**
     * [2026-12-06] ⚠⚠ THE ONE DEEZER-SPECIFIC STEP IN THIS EXTENSION-AGNOSTIC FILE, AND WHY IT IS HERE (the user's decision).
     * Tidal answers with ISRCs, and Deezer's public `track/isrc:<ISRC>` returns the SAME track id the Deezer extension uses,
     * so a Tidal song maps to Deezer by id instead of by text search. Measured 2026-12-05 (radio-probe probe4-isrc.log):
     * 24 of 24 Tidal similar-track ISRCs found, 200-400 ms each, two of them readable=false (not streamable here),
     * which are dropped. The text search misses titles such as "Dream A Little Dream Of Me - Remastered (Album Version
     * With Introduction)" that matches() cannot equate. No other extension has a public ISRC lookup, so every other
     * extension keeps the search; here too every candidate without an ISRC, or whose ISRC Deezer lacks, is searched.
     * It is an app-side step because the extension API has no "track by ISRC" call to put it behind.
     * ⚠️ IT QUEUES A MINIMAL TRACK (id, title, artist, album, cover, duration, ISRC) AND RELIES ON TWO DEEZER-EXTENSION
     * BEHAVIOURS, both checked in source on 2026-12-06:
     *   1. DeezerTrackClient.loadTrack re-fetches a track by id when its token is not usable (`!original.hasUsableToken()
     *      && !onlyTokenMissing`; this track has no TRACK_TOKEN and no FILESIZE_MP3_MISC, so it always re-fetches), keeps
     *      this track's artist, album and cover, and takes the token and the other extras from the fresh record. The
     *      user dates that re-fetch Jul 7-8.
     *   2. The allowSubstitute / allowRetoken split in DeezerTrackClient.createStreamableForQuality (the user dates it
     *      Oct 24-26), which bounds the substitute and the re-token at one each, so the re-fetched record's FALLBACK_ID
     *      works as for any other row.
     * If either changes, this is the caller that breaks: a track with no token and no re-fetch cannot play.
     * Only when Deezer is the playing extension itself: under Unified the queued track would need Unified's own wrapping,
     * so Unified over Deezer keeps the search.
     * [2026-12-24] KEPT, NOT REPLACED BY THE SEARCH ALONE (the user's decision). Tested on 80 Tidal songs, on a PC with a guest
     * session: the search found 80, this lookup 74 (the other 6: 5 not playable here, 1 ISRC Deezer lacks). No wrong songs; the
     * search picked another version or master for about 7. A radio-style run took 0.7 s with this lookup and 1.5 s with the search
     * (medians; slowest 2.3 s and 3.5 s). Kept because the search alone ran out of its 6 s on a phone in September (4 songs of 6;
     * the user's record). Searches ran one at a time then, three at a time since 2026-12-06 (SEARCH_PARALLEL).
     * If Deezer closes the public API, the search takes over (DeezerPublic.closed).
     */
    private class DeezerIsrcMatcher(private val search: SearchMatcher) : RadioSourceChain.Matcher {
        // [2026-12-24] This run's lookups, for DeezerPublic.onUnreachableRun. One matcher per run (similarTracks).
        private val goodBefore = DeezerPublic.goodAnswers
        private var unreachable = false
        private var otherFailure = false

        fun endRun() {
            if (unreachable && !otherFailure && DeezerPublic.goodAnswers == goodBefore && search.answered)
                DeezerPublic.onUnreachableRun()
        }

        override suspend fun match(candidates: List<Candidate>, want: Int, budgetMs: Long): MatchRun {
            // [2026-12-24] No lookups once Deezer's public API is closed: the search takes every candidate, as it does the misses.
            if (DeezerPublic.closed) return search.match(candidates, want, budgetMs)
            val started = System.currentTimeMillis()
            val withIsrc = candidates.filter { it.title != null && !it.isrc.isNullOrBlank() }.take(MAX_SEARCHES)
            val matched = mutableListOf<Track>()
            val missed = mutableListOf<Candidate>()
            var looked = 0
            var failed = false
            val completed = withTimeoutOrNull(minOf(SEARCH_BUDGET_MS, budgetMs).coerceAtLeast(1L)) {
                for (chunk in withIsrc.chunked(ISRC_PARALLEL)) {
                    if (matched.size >= want) break
                    val left = budgetMs - (System.currentTimeMillis() - started)
                    val hits = coroutineScope {
                        chunk.map { c -> async { c to DeezerPublic.trackByIsrc(c.isrc!!, left) } }.awaitAll()
                    }
                    looked += chunk.size
                    for ((c, hit) in hits) when (hit) {
                        is DeezerPublic.IsrcHit.Found ->
                            if (matched.size < want && matched.none { it.id == hit.track.id }) matched += hit.track
                        DeezerPublic.IsrcHit.Missing -> missed += c
                        is DeezerPublic.IsrcHit.Failed -> {
                            failed = true
                            missed += c
                            if (hit.unreachable) unreachable = true else otherFailure = true
                        }
                    }
                    // [2026-12-24] Closed during this run: the ones not asked yet go to the search too.
                    if (DeezerPublic.closed) { missed += withIsrc.drop(looked); break }
                }
                true
            }
            if (completed == null) failed = true
            val left = budgetMs - (System.currentTimeMillis() - started)
            val rest = candidates.filterNot { it in withIsrc } + missed
            if (matched.size >= want || rest.isEmpty() || left < MIN_STEP_MS)
                return MatchRun(matched, looked, failed = failed && matched.isEmpty())
            val more = search.match(rest, want - matched.size, left)
            val all = matched + more.matched.filter { t -> matched.none { it.id == t.id } }
            return MatchRun(
                all.take(want), looked + more.searched,
                failed = all.isEmpty() && (failed || more.failed), noSearchClient = more.noSearchClient,
                // [2026-12-07] Only the extension search can be stuck; the ISRC lookups are this app's own requests.
                stuck = more.stuck,
            )
        }

        private companion object {
            // Lookups in flight at once: the probe's 200-400 ms each, three at a time, puts six matches near 1 s.
            const val ISRC_PARALLEL = 3
        }
    }

    /**
     * One candidate, one search. The loop, the caps and the budget live at the call site so that a timeout
     * can keep what it already has — see the partial-append note there.
     *
     * ⚠️ DELIBERATELY SIMPLE, NOT CLEVER. Wrong matches are acceptable here — live versions and
     * re-recordings already reach the queue today with older catalogue, and a wrong-but-plausible neighbour
     * beats silence. The failure mode of cleverness is worse than the failure mode of strictness: a
     * mis-scored fuzzy match is unexplainable, a dropped candidate is one fewer track. So: exact-ish compare
     * after the same version-suffix strip the append dedup uses, first result only, no scoring.
     * [CORRECTED 2026-12-06] Not the first result only any more: the first result on the page whose RadioMatch keys equal the
     * candidate's. Still no scoring, so the reason above stands; the keys are coarser than the strip (see RadioMatch).
     * [2026-12-06] Plus an equal ISRC anywhere on the page (SearchMatcher), which is exact, not fuzzy.
     *
     * ⚠️ THIS CALL WRITES THE USER'S SERVER-SIDE SEARCH HISTORY, AND THAT IS AN OPEN DEFECT.
     * DeezerSearchClient.loadSearchFeed calls api.setSearchHistory(query) unconditionally when the history
     * setting is on, so every candidate searched here — matched or not — becomes a "Recent" entry on the
     * user's Deezer account. Reported from device: twelve junk queries per exhausted station, the user's own
     * searches pushed out. The app-side local store (SearchViewModel.saveInHistory) is NOT involved; it has
     * one caller and that caller is the user-typed path.
     * THE FIX IS NOT HERE — loadSearchFeed is the only entry point SearchFeedClient exposes and the write is
     * inside the extension, so it needs a non-gesture signal on the common interface (a defaulted overload,
     * safe because the app supplies `common` at runtime). Two other callers share the defect:
     * AndroidAutoCallback's voice search and its browse SEARCH node. MAX_SEARCHES is what bounds the damage
     * until then.
     * [CORRECTED 2026-11-21] NOT AN OPEN DEFECT for Deezer: fixed in 1c15f7f3 (2026-09-10), the signal described above. SearchFeedClient
     * has loadSearchFeed(query, isUserInitiated); this call passes false, and DeezerSearchClient's loadSearchFeed writes history only
     * when it is true (`history && isUserInitiated`). AndroidAutoCallback's browse SEARCH node passes false too. Its voice search
     * (performSearch) still uses the one-argument form, which Deezer treats as user-initiated: the driver asked for that search.
     * What remains is extension-side: one that does not override the two-argument form falls back to the one-argument call and
     * still writes (SearchFeedClient's "BEST-EFFORT ACROSS EXTENSIONS" note). Nothing in this app can stop that.
     *
     * NOTE ON PRECEDENT: the smarttracklist work is NOT a precedent for this — it resolved by ID
     * (GraphQL edges[].node.id -> song.getListData), never by text. The template is
     * AndroidAutoCallback.performSearch, which this mirrors.
     */
    private suspend fun SearchFeedClient.searchOne(query: String, preferTab: String?): List<Track> {
        val feed = loadSearchFeed(query, isUserInitiated = false)
        // [2026-11-15] UNDER UNIFIED, THE SEED'S OWN EXTENSION FIRST (OpenGonic-through-Unified review, the user's decision).
        // [preferTab] is the seed's extras[EXTENSION_ID] when the station plays through Unified (similarTracks), else null.
        // With two or more sub-extensions, Unified's search feed has one tab per sub-extension, its id the sub-extension's
        // (UnifiedExtension.feed), and none is "TRACK", so this used to take the first tab: the first enabled sub-extension,
        // whichever catalogue the seed came from. With one sub-extension the tabs are that extension's own, no id matches,
        // and the search runs as before.
        // Case-insensitive TRACK tab, with a firstOrNull fallback for extensions that name it differently.
        // [2026-11-21] "track", "tracks" or "songs", any case, not only "TRACK": OpenGonic's tab ids equal their titles
        // ("All", "Tracks", "Folders", per OpenGonic's SearchFeedClientImpl), so "TRACK" missed and the fallback read its All
        // tab, a top-5 preview, instead of the full track list. Deezer's id is "TRACK" and is unchanged. Under Unified with two
        // or more sub-extensions this does not help: Unified fills each sub-extension's tab from that extension's FIRST tab
        // (UnifiedExtension.getFeedData), which is All for both Deezer and OpenGonic. Left as is, the user's decision.
        val tab = preferTab?.let { id -> feed.notSortTabs.firstOrNull { it.id == id } }
            ?: feed.notSortTabs.firstOrNull { t -> TRACKS_TAB_IDS.any { t.id.equals(it, ignoreCase = true) } }
            ?: feed.notSortTabs.firstOrNull()
        val (shelves, _) = feed.getPagedData(tab).pagedData.loadPage(null)
        return shelves.toTracks()
    }

    // [2026-12-06] A song's identity for the local fill's one-version-per-song pick: RadioMatch.dedupKey, the key behind
    // PlayerRadio's `ta:` dedup, so the matcher and the append agree on what counts as one song.
    private fun songKey(t: Track) = RadioMatch.dedupKey(t.title, t.artists.firstOrNull()?.name?.trim().orEmpty())

    private fun matches(track: Track, s: Candidate): Boolean {
        val title = s.title ?: return false
        // [2026-11-23] OR THE CANDIDATE'S TITLE UP TO " - " (the user's decision): Last.fm writes "Looby Loo - Adaptation for Babies
        // and Toddlers" where Deezer has "Looby Loo (Adaptation for Babies and Toddlers)", which strip() reduces to "looby loo".
        // Three of Playsongs People's 25 Last.fm top tracks missed on that alone (Deezer's public search, 2026-11-23). Here only, not
        // in strip(), which the append dedup shares (PlayerRadio.stripVersionSuffix). The exact compare still comes first, so a
        // title equal on both sides, " - " and all, matches as before.
        // [2026-12-06] Kept for the new sources: Tidal and Deezer titles carry the same " - Remastered" shape.
        // [2026-12-06] Now RadioMatch.sameSong: both titles cut at " - " and stripped of "( )" and "[ ]" suffixes, and the artist
        // compared without "The", "&"/"and" or a featuring credit, against any of the track's artists or a part of one. An
        // OpenGonic station matched 0 of 30 on "The Beach Boys" against "Beach Boys" alone. Still exact: keys, no score.
        return RadioMatch.sameSong(s.artist, title, track.artists.map { it.name }, track.title)
    }

    // ⚠️ USES PlayerRadio's DEFINITION — THERE IS EXACTLY ONE APP-SIDE COPY, AND IT MUST STAY THAT WAY.
    // This file briefly carried its own identical regex, which made THREE in the tree. Two of those three
    // were both in the `app` module and had no justification at all: an internal reference is free.
    // The remaining duplication (app <-> DeezerRadioClient) is the only genuine one, and it stays — see
    // the note on PlayerRadio.VERSION_SUFFIX for why `common` is not the answer.
    // [2026-12-06] That note is now at PlayerRadio.stripVersionSuffix, and the regex in RadioMatch.
    // IF YOU NEED THIS NORMALISER IN A FOURTH APP-SIDE PLACE, REFERENCE IT; DO NOT RETYPE IT.
    private fun String.strip() = PlayerRadio.stripVersionSuffix(this).lowercase()

    private suspend fun List<Shelf>.toTracks(): List<Track> = flatMap { shelf ->
        when (shelf) {
            is Shelf.Item -> listOfNotNull(shelf.media as? Track)
            is Shelf.Lists.Tracks -> shelf.list
            is Shelf.Lists.Items -> shelf.list.filterIsInstance<Track>()
            else -> emptyList()
        }
    }
}
