package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.clients.AlbumClient
import dev.brahmkshatriya.echo.common.clients.ArtistClient
import dev.brahmkshatriya.echo.common.clients.FollowClient
import dev.brahmkshatriya.echo.common.clients.HomeFeedClient
import dev.brahmkshatriya.echo.common.clients.LibraryFeedClient
import dev.brahmkshatriya.echo.common.clients.LikeClient
import dev.brahmkshatriya.echo.common.clients.LoginClient
import dev.brahmkshatriya.echo.common.clients.LyricsClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.PlaylistEditClient
import dev.brahmkshatriya.echo.common.clients.QuickSearchClient
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.clients.SaveClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.clients.ShareClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.clients.TrackerClient
import dev.brahmkshatriya.echo.common.clients.TrackerMarkClient
import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.helpers.WebViewRequest
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.NetworkRequest
import dev.brahmkshatriya.echo.common.models.NetworkRequest.Companion.toGetRequest
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.QuickSearchItem
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.models.TrackDetails
import dev.brahmkshatriya.echo.common.models.User
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.SettingCategory
import dev.brahmkshatriya.echo.common.settings.SettingList
import dev.brahmkshatriya.echo.common.settings.SettingSlider
import dev.brahmkshatriya.echo.common.settings.SettingSwitch
import dev.brahmkshatriya.echo.common.settings.Settings
import dev.brahmkshatriya.echo.extension.DeezerCountries.getDefaultCountryIndex
import dev.brahmkshatriya.echo.extension.objOrNull
import dev.brahmkshatriya.echo.extension.arrOrNull
import dev.brahmkshatriya.echo.extension.DeezerCountries.getDefaultLanguageIndex
import dev.brahmkshatriya.echo.extension.clients.DeezerAlbumClient
import dev.brahmkshatriya.echo.extension.clients.DeezerArtistClient
import dev.brahmkshatriya.echo.extension.clients.DeezerHomeFeedClient
import dev.brahmkshatriya.echo.extension.clients.DeezerLibraryClient
import dev.brahmkshatriya.echo.extension.clients.DeezerLyricsClient
import dev.brahmkshatriya.echo.extension.clients.DeezerPlaylistClient
import dev.brahmkshatriya.echo.extension.clients.DeezerRadioClient
import dev.brahmkshatriya.echo.extension.clients.DeezerSearchClient
import dev.brahmkshatriya.echo.extension.clients.DeezerTrackClient
import dev.brahmkshatriya.echo.extension.api.DeezerTrack
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

class DeezerExtension : HomeFeedClient, TrackClient, LikeClient, RadioClient,
    SearchFeedClient, QuickSearchClient,AlbumClient, ArtistClient, FollowClient, PlaylistClient, LyricsClient, ShareClient,
    TrackerClient, TrackerMarkClient, LoginClient.WebView, LoginClient.CustomInput,
    LibraryFeedClient, PlaylistEditClient, SaveClient {

    private val extensionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val session by lazy { DeezerSession.getInstance() }
    private val api by lazy { DeezerApi(session) }
    private val parser by lazy { DeezerParser(session) { api.mixCovers.on(it) } }
    private var likedTrackIds: HashSet<String>? = null
    // The Loved Tracks playlist id, for DeezerPlaylistClient.loadPlaylist's protection of that list. null = not fetched yet this
    // session; "" = fetched and there is none, or the fetch failed (remembered, like likedTrackIds' failure
    // path, so a failing account costs one request per session, not one per playlist opened).
    // [CORRECTED 2026-11-06] likedTrackIds no longer remembers a failure (fetchLiked). This id still does.
    private var lovedTracksId: String? = null

    /**
     * The Loved Tracks playlist id, fetched at most once per session, or null.
     * ⚠⚠ LAZY, FROM ONE ORDINARY LOAD ONLY (Library's tile was the other until 2026-12-30) -
     * DeezerPlaylistClient.loadPlaylist for a playlist the user owns (isEditable) - NEVER FROM setLoginUser,
     * onExtensionSelected, onLogin or any other injection/login path. A throw out of start-up aborted setLoginUser and locked
     * every Deezer user out (1108, see onExtensionSelected); a network call there is exactly that risk.
     * ⚠️ BEST-EFFORT: any failure means no protection for that list and is remembered for the session; cancellation rethrows.
     * ⚠️ NO REQUEST WITHOUT A REAL USER (hasUserId: blank or guest "0"), checked BEFORE the cache read for
     * the same reason isTrackLoved does - a guest answer must not be remembered into a later login.
     */
    suspend fun lovedTracksIdOrNull(): String? {
        if (!api.hasUserId) return null
        lovedTracksId?.let { return it.ifEmpty { null } }
        val id = try {
            api.lovedTracksId()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        lovedTracksId = id.orEmpty()
        return id
    }

    override suspend fun getSettingItems(): List<Setting> {
        return listOf(
            SettingList(
                "Use Proxy",
                "proxy",
                "Use proxy to prevent GEO-Blocking",
                mutableListOf("No Proxy", "UK 1", "UK 2", "RU 1", "RU 2", "MD"),
                mutableListOf("", "uk1.proxy.murglar.app", "uk2.proxy.murglar.app", "ru1.proxy.murglar.app", "ru2.proxy.murglar.app", "md.proxy.murglar.app"),
                0
            ),
            SettingSwitch(
                "Enable Logging",
                "log",
                "Enables logging to deezer",
                true
            ),
            SettingSwitch(
                "Enable Search History",
                "history",
                "Enables the search history",
                true
            ),
            SettingCategory(
                "Quality",
                "quality",
                mutableListOf(
                    SettingList(
                        "Wi-Fi Streaming Quality",
                        "unmetered_stream_quality",
                        "Audio quality used on Wi-Fi or unmetered connections",
                        mutableListOf("High (FLAC)", "Medium (320kbps)", "Low (128kbps)", "Auto (Global App Setting)"),
                        mutableListOf("highest", "medium", "lowest", "off"),
                        3
                    ),
                    SettingList(
                        "Mobile Data Streaming Quality",
                        "stream_quality",
                        "Audio quality used on mobile data connections",
                        mutableListOf("High (FLAC)", "Medium (320kbps)", "Low (128kbps)", "Auto (Global App Setting)"),
                        mutableListOf("highest", "medium", "lowest", "off"),
                        // index 2 == "lowest" == 128kbps. Deliberately NOT "off" (Auto): Auto falls
                        // through to the APP-level stream_quality, which defaults to "medium", so
                        // mobile data would stream 320kbps. Pinning it here caps mobile data while
                        // Wi-Fi stays on index 3 (Auto) and therefore still gets the app's Medium.
                        // [CORRECTED 2026-11-03] The premise no longer holds: the app-level stream_quality
                        // default is "lowest" again (the May 17 decision, restored at PlayerService.select),
                        // so Auto here would also give 128 on mobile. The pin is now redundant but harmless.
                        // The Wi-Fi half still holds - the app-level Wi-Fi default is "medium" again.
                        2
                    ),
                    SettingSwitch(
                        "Use HiFi FLAC",
                        "flac_24",
                        "Use HiFi FLAC when available (up to 24 Bit / 192 kHz)",
                        true
                    ),
                    SettingSlider(
                        "Image Quality",
                        "image_quality",
                        "Choose your preferred image quality (Can impact loading times)",
                        // 480 = 120 * 4, on the slider's step grid (120..1920 step 120). Mirrored at
                        // DeezerParser's getInt fallback, which is the only read.
                        480,
                        120,
                        1920,
                        120
                    )
                )
            ),
            SettingCategory(
                "Language & Country",
                "langcount",
                mutableListOf(
                    SettingList(
                        "Language",
                        "lang",
                        "Choose your preferred language for loaded stuff",
                        DeezerCountries.languages.map { it.name },
                        DeezerCountries.languages.map { it.code },
                        getDefaultLanguageIndex(session.settings)
                    ),
                    SettingList(
                        "Country",
                        "country",
                        "Choose your preferred country for browse recommendations",
                        DeezerCountries.countries.map { it.name },
                        DeezerCountries.countries.map { it.code },
                        getDefaultCountryIndex(session.settings)
                    )
                )
            ),
            SettingCategory(
                "Appearance",
                "appearance",
                mutableListOf(
                    SettingList(
                        "Shelf Type",
                        "shelf",
                        "Choose your preferred shelf type",
                        mutableListOf("Grid", "Linear"),
                        mutableListOf("grid", "linear"),
                        0
                    )
                )
            )
        )
    }

    override fun setSettings(settings: Settings) {
        session.settings = settings
    }

    /**
     * ⚠⚠ [REVERTED 2026-09-23 - THE RETHROW LOGGED A WORKING USER OUT ON UPDATE TO BUILD
     * 1108 AND THEN BLOCKED THEM FROM LOGGING BACK IN. Everything below is kept: it is accurate
     * about WHICH exception travels and WHERE IT COMES FROM, and wrong about the only thing that
     * mattered - WHEN IT FIRES.]
     *
     * ⚠⚠ THE THROW BELOW IS NOT A CREDENTIAL FAILURE. IT IS THE NORMAL STATE OF EVERY COLD
     * START. DeezerExtension.setLoginUser is the SOLE credential hydration path in a fresh process -
     * arl, sid, token, userId, licenseToken, email and pass ALL come from the Room User.extras it
     * reads. Until it runs, session.credentials is ALL EMPTY, so handleArlExpiration takes
     * `creds.arl.isEmpty()` -> isArlExpired -> email/pass also empty -> `else if (isArlExpired)`
     * -> throw LoginRequired. NO NETWORK IS INVOLVED AND NOTHING IS WRONG WITH THE ACCOUNT.
     *
     * ⚠⚠ AND THIS IS NOT ONLY A SOURCE READING - THE PROJECT RECORD PREDICTED IT BEFORE
     * THE INCIDENT, WHICH IS WHY IT IS WORTH CITING RATHER THAN JUST ASSERTING. An earlier session
     * established the same hydration point independently: "setLoginUser() writes these values later
     * via DB flow asynchronously" - token, userId, licenseToken and sid all arrive through it. That
     * asynchrony ALREADY CAUSED ONE BUG IN MAY, fixed by adding a SYNCHRONOUS updateCredentials
     * because setLoginUser was too late.
     * ⚠️ THAT MAY FIX IS STILL IN THIS FILE AND IS THE CHECKABLE HALF OF THE CITATION:
     * onLogin's ARL branch calls api.getSid() / api.makeUser() and then writes token, userId,
     * licenseToken and sid straight onto the session from `userList.first().extras`, instead of
     * waiting for the host's DB flow to deliver setLoginUser. It exists precisely because the
     * hydration is late. So "credentials are empty until setLoginUser runs" is a documented property
     * of this extension with a shipped fix behind it, not a reading taken during the post-mortem -
     * and the same lateness that cost a spurious prompt in May cost the whole login in September.
     * (Same shape as the SECOND synchronous write, setCredentialsRejected(false) in the email/pass
     * branch, whose own note gives the identical reason. Three instances of one lateness.)
     *
     * ⚠⚠ AND setLoginUser CANNOT RUN UNTIL THIS BLOCK SUCCEEDS. Read Injectable.value():
     *     val t = data.value.getOrThrow()
     *     injections.forEach { it(t) }        <- THIS block. Throws here.
     *     injections = emptyList()
     *     injectionsMap.values.forEach { it(t) }   <- setLoginUser lives HERE. Never reached.
     *     injectionsMap.clear()
     * ExtensionLoader's currentUsersFlow collector delivers setLoginUser through
     * `injectable.injectOrRun("user")`, which QUEUES INTO injectionsMap whenever `data` is not yet
     * initialized - the normal cold-start order, since that collector runs before any UI touches
     * value(). So the rethrow aborts value() one line above the hydration it is complaining about.
     * The list is never cleared either, so EVERY later value() re-runs this block, throws on the
     * same empty credentials, and strands the same queued injection. It never self-heals.
     *
     * ⚠⚠ THE SECOND-ORDER CONSEQUENCE IS THE ONE THE USER SEES: a failed value() is a
     * Result.failure, ExtensionUtils.isClient<T>() is `instance.value().getOrNull() is T`, and
     * LoginViewModel.init computes totalClients through extension.get { } - the same value(). It
     * gets 0 and renders "Login is not supported in Deezer". THE LOGIN UI IS A CAPABILITY CHECK,
     * so an extension that cannot be injected cannot be logged into. Locked out, permanently, with
     * intact credentials sitting in Room the whole time.
     *
     * ⚠️ credentialsRejected IS NOT REQUIRED FOR ANY OF THIS AND MUST NOT BE DELETED CHASING
     * IT. The lockout above needs no flag, no rejection and no network. Separately, with dead
     * credentials the flag branch throws the SAME LoginRequired from the same place, so the flag
     * only decides whether the lockout costs a round trip. Both roads led here; the rethrow was
     * the road.
     *
     * ⚠️ WHAT THE REVERT COSTS, MEASURED: almost nothing. The sign-in affordance does NOT
     * come from here. DeezerHomeFeedClient.loadHomeFeed calls handleArlExpiration() INSIDE its
     * PagedData.Single lambda, so a genuinely dead credential still reaches PagedSource.transform
     * -> toAppException -> FeedLoadingAdapter's LoginRequired holder on the first Home load, which
     * in practice IS app open. 34 call sites across the extension do the same. What the rethrow
     * added was the case where nothing is loaded at all - a nicety, paid for with a lockout.
     *
     * ⚠️ WHAT ANY FUTURE PROMPT-AT-OPEN DESIGN MUST SATISFY, so this is not re-attempted
     * blind: (a) it may not run inside the injection block, because a throw there takes the
     * extension's whole capability surface down with it; and (b) it must fire on a state that
     * means "refused", not on one that merely means "not hydrated yet" - those are indistinguishable
     * at this call site today, which is the actual defect the rethrow exposed.
     *
     * THE SUPERSEDED REASONING FOLLOWS, and the parts about cancellation shapes still stand.
     *
     * ⚠⚠ THE runCatching LETS ClientException.LoginRequired THROUGH AND SWALLOWS THE REST,
     * AND THAT ASYMMETRY IS THE POINT. It used to swallow everything, which meant THE EARLIEST
     * MOMENT WE KNOW THE CREDENTIALS ARE DEAD WAS THE ONE MOMENT WE SAID NOTHING: a user whose
     * stored credentials had gone stale got silence at app open and only met the sign-in prompt
     * when they next tapped a track.
     * The chain that produces it, traced rather than assumed: handleArlExpiration -> api.makeUser()
     * -> callApi("deezer.getUserData") -> the invalid-CSRF branch -> a silent re-login -> refused
     * -> DeezerAuthRejectedException -> converted there to LoginRequired. The conversion was always
     * working; this line was discarding its result.
     *
     * ⚠️ EVERYTHING ELSE IS STILL SWALLOWED, DELIBERATELY. Selecting an extension must not
     * fail because a background token refresh hit a network error - that would make the extension
     * unselectable while offline. Only the one exception the user can ACT on gets through.
     *
     * ⚠⚠ CancellationException IS STILL SWALLOWED HERE. THE SHAPE IS NOW ESTABLISHED -
     * RETHROW-CORRECT - AND IT IS STILL NOT CHANGED HERE, because that is a separate decision from
     * the LoginRequired rethrow above. Recorded in full so it is not re-derived.
     *
     * THE THIRD WORKED INSTANCE OF THE THREE-SHAPES RULE, AND THE DISCRIMINATOR IS: WHAT IS WAITING
     * ON COMPLETION?
     *   CoroutineUtils.futureCatching  RETHROW IS WRONG. It bridges a coroutine to a
     *     ListenableFuture; a rethrow leaves the future uncompleted and Media3 waits forever. The
     *     exception has no destination that satisfies the future's contract. (Still parked, on
     *     exactly that blocker.)
     *   ContextUtils.listenFuture      OPPOSITE POLARITY - swallowing IS the fix there.
     *   THIS SITE                      RETHROW IS CORRECT. Three reasons, in order of weight:
     *     (a) Nothing is waiting on a completion signal. This is a plain suspend function in a
     *         coroutine-to-coroutine chain, so cancellation has a well-defined destination - the
     *         caller's Job - and nothing is stranded by letting it travel there.
     *     (b) The swallow does not merely LOSE an exception, it CORRUPTS STATE. Injectable.value()
     *         runs `injections.forEach { it(t) }` and only then `injections = emptyList()`. A
     *         swallowed cancellation lets the forEach complete, so the injection list is marked DONE
     *         though the ARL refresh never ran - and can never re-run for that instance. Rethrowing
     *         leaves the injections pending and the block self-heals on the next value().
     *         Sharper still, the same function then behaves two ways: the plain assignment
     *         `injections = emptyList()` executes (no cancellation check), while the suspending
     *         `injectionsMap.values.forEach` throws at its first suspension point and
     *         `injectionsMap.clear()` never runs. The LIST leaks into "done"; the MAP correctly
     *         stays pending.
     *     (c) The rest of the path already obeys the convention - ExtensionUtils.get routes through
     *         toAppException, which has `is CancellationException -> throw this`. This is the ONLY
     *         link in the chain that breaks it.
     * ⚠️ AND IT IS REACHABLE, WHICH IS WHY IT IS NOT INERT. onExtensionSelected has two call
     * sites with OPPOSITE exposure: ExtensionLoader.setupMusicExtension launches it on a
     * SupervisorJob scope that nothing ever cancels, but ExtensionLoader.injected puts it in the
     * INJECTION BLOCK, which runs lazily on whichever coroutine first calls Injectable.value() -
     * LoginViewModel's viewModelScope, an AA future, any collectLatest block. Those cancel routinely.
     * ⚠️ RESOLVING THIS TELLS US NOTHING ABOUT futureCatching. Its blocker is a property of
     * the FUTURE BRIDGE, not of cancellation handling, so a verdict here does not transfer. Three
     * sites, three answers, one shared symptom - which is the rule's point, not a counterexample.
     */
    override suspend fun onExtensionSelected() {
        session.settings?.let { setSettings(it) }
        // ⚠⚠ EVERYTHING IS SWALLOWED HERE, CancellationException INCLUDED, AND
        // THAT IS DELIBERATE - DO NOT ADD A RETHROW OF ANY TYPE. Any throw out of this
        // function aborts Injectable.value() before injectionsMap reaches setLoginUser, and a
        // throwing injection block is never cleared - so every later value() re-runs and
        // re-throws. That is the 1108 lockout (Sep 14-23 record, section 7): a healthy account
        // was locked out of the extension with valid credentials in Room, and the login screen
        // reported "login is not supported" because the same value() gated it.
        // ⚠️ A CANCELLATION RETHROW WAS PROPOSED AND DROPPED, 2026-10-22 (Evoe
        // 31af449c). Structured concurrency would prefer it, but the benefit here is near zero -
        // selection-time work is fire-and-forget and nothing awaits its result - against the
        // same mechanism and the same line that produced the lockout. The sign-in prompt does
        // not depend on this site: every other handleArlExpiration caller still throws, and
        // ExceptionUtils routes AppException.LoginRequired to the login screen.
        runCatching { handleArlExpiration() }
    }

    //<============= HomeTab =============>

    private val deezerHomeFeedClient by lazy { DeezerHomeFeedClient(this, api, parser) }

    override suspend fun loadHomeFeed(): Feed<Shelf> = deezerHomeFeedClient.loadHomeFeed(shelf)

    //<============= Library =============>

    private val deezerLibraryClient by lazy { DeezerLibraryClient(this, api, parser) }

    override suspend fun loadLibraryFeed(): Feed<Shelf> = deezerLibraryClient.loadLibraryFeed()

    override suspend fun addTracksToPlaylist(
        playlist: Playlist,
        tracks: List<Track>,
        index: Int,
        new: List<Track>
    ) {
        new.forEach { refuseEpisode(it, "Adding a podcast episode to a playlist") }
        handleArlExpiration()
        api.addToPlaylist(playlist, new)
    }

    override suspend fun removeTracksFromPlaylist(
        playlist: Playlist,
        tracks: List<Track>,
        indexes: List<Int>
    ) {
        handleArlExpiration()
        api.removeFromPlaylist(playlist, tracks, indexes)
    }

    override suspend fun createPlaylist(title: String, description: String?): Playlist {
        handleArlExpiration()
        val jsonObject = api.createPlaylist(title, description)
        val id = jsonObject["results"]?.jsonPrimitive?.content.orEmpty()
        val playlist = Playlist(
            id = id,
            title = title,
            description = description,
            isEditable = true
        )
        return playlist
    }

    override suspend fun deletePlaylist(playlist: Playlist) {
        handleArlExpiration()
        api.deletePlaylist(playlist.id)
    }

    override suspend fun editPlaylistMetadata(
        playlist: Playlist,
        title: String,
        description: String?
    ) {
        handleArlExpiration()
        api.updatePlaylist(playlist.id, title, description)
    }

    /**
     * ⚠⚠ A PODCAST EPISODE IS NOT A SONG (2026-11-02). Every Track branch here is a SONG endpoint keyed by id
     * (favorite_song for like and save, playlist.addSongs, the loved-songs set for the reads), so an episode id sent
     * to one of them names whatever song has that number. Refused with NotSupported, the type the app already shows
     * as "not supported", and read back as not liked / not saved. Deezer's own episode favourites are not wired;
     * that would be a feature, not this fix.
     * [CORRECTED 2026-11-02, same day] "the app reads neither isLikeable nor isSaveable, so the guard is here" was
     * wrong - the grep behind it was cut short. MediaMoreBottomSheet's Like and Save rows honour both (and on
     * Oct 30-31 isSaveable = false removed "Remove from library" from Favorite tracks, confirmed on the device), so
     * DeezerParser.toEpisode now clears them and the player hearts read isLikeable. This guard stays as the safety
     * net for anything that still calls in (an episode built before this change, another entry point).
     */
    private fun refuseEpisode(item: EchoMediaItem, operation: String) {
        if (item is Track && item.type == Track.Type.Podcast) throw ClientException.NotSupported(operation)
    }

    override suspend fun likeItem(item: EchoMediaItem, shouldLike: Boolean) {
        refuseEpisode(item, "Liking a podcast episode")
        handleArlExpiration()
        when (item) {
            is Track -> {
                if (shouldLike) {
                    noteLiked(item, true)
                    api.addFavoriteTrack(item.id)
                } else {
                    noteLiked(item, false)
                    api.removeFavoriteTrack(item.id)
                }
            }
            // [2026-11-26] An album's heart is its Deezer favourite, the same call saveToLibrary's Album branch makes
            // (DeezerParser.toAlbum sets isLikeable). Shows are not hearted; they keep Save.
            is Album -> if (item.type != Album.Type.Show) {
                if (shouldLike) api.addFavoriteAlbum(item.id) else api.removeFavoriteAlbum(item.id)
            }
            // [2026-11-26] Likewise a playlist's heart is its favourite, saveToLibrary's Playlist call (DeezerParser.toPlaylist
            // sets isLikeable on playlists that are not yours).
            is Playlist -> if (shouldLike) api.addFavoritePlaylist(item.id) else api.removeFavoritePlaylist(item.id)
            else -> {}
        }
    }

    override suspend fun isItemLiked(item: EchoMediaItem): Boolean = when (item) {
        is Track -> item.type != Track.Type.Podcast && isTrackLoved(item)
        // [2026-11-26] Same check as isItemSaved's Album branch.
        is Album -> item.type != Album.Type.Show && getIsItemSaved(api::getAlbums, "ALB_ID", item.id)
        // [2026-11-26] Same check as isItemSaved's Playlist branch.
        is Playlist -> getIsItemSaved(api::getPlaylists, "PLAYLIST_ID", item.id)
        else -> false
    }

    /**
     * Loved-list membership, session-cached. ONE definition, because for a Deezer TRACK the heart
     * ([isItemLiked]) and the library toggle ([isItemSaved]) are the SAME question against the SAME
     * endpoint: favorite_song.getList with tab="loved", matched on SNG_ID.
     *
     * ⚠⚠ isItemSaved USED TO FETCH THE LIST ITSELF, PER TRACK, AND THAT IS WHAT
     * BROKE PLAYBACK. Cached.loadMedia runs five capability probes on every UNCACHED load, and a
     * track's prepare is one of those loads (StreamableLoader.loadTrack → loadMedia). Track
     * .isSaveable defaults to true and DeezerParser never clears it for a track, so a fresh install
     * with an empty cache fetched nb=10000 loved tracks ONCE PER TRACK just to answer one boolean -
     * and when the session had no real user id, the refusal failed the prepare outright (1146).
     * ⚠⚠ THE SAME SHAPE THE MAY 2026 FIX ALREADY CLOSED FOR THE HEART, AND
     * THIS IS THE TWIN IT MISSED. e93d17b2 (2026-05-29, "battery drain") added likedTrackIds +
     * fetchLikedTrackIds (now fetchLiked) so isItemLiked stopped fetching per call; isItemSaved's Track branch was
     * already routed through api::getTracks at that point (present since the module landed,
     * 8f4c2f29, 2026-04-22) and was left alone. Nothing was re-introduced - one of two call sites
     * of one endpoint was fixed. If a third ever appears, it belongs here too.
     * ⚠️ NO REQUEST WITHOUT A REAL USER - see DeezerApi.hasUserId. Checked
     * BEFORE the cache read deliberately: a short-circuit must not populate likedTrackIds, or a
     * login later in the same session would keep answering from an empty set.
     * ⚠️ A FAILED FETCH STILL CACHES AN EMPTY SET, UNCHANGED AND ON PURPOSE.
     * That is what keeps "one fetch per session" true on the failure path too; the cost is that
     * hearts read empty until the next session, which is the pre-existing trade recorded at
     * DeezerTrack.addFavoriteTrack. Do not "fix" it by retrying - that is the per-track fetch
     * above, back again.
     * [CORRECTED 2026-11-06] A failed fetch no longer caches anything (user decision). The cost named above became bigger once
     * warmLiked could be the fetch that fails: empty hearts all session. What the empty set protected, no repeated fetch while the
     * request is failing (e93d17b2's battery drain), is now ensureLiked's 60 s cooldown, so a retry is at most one a minute.
     * And a failure now THROWS rather than answering false: Cached.loadMedia writes the answer into the song's media state, and a
     * cache hit skips the probes, so a false here stayed that song's heart with no later ask to correct it. A throw is
     * probeOrNull's "unknown" and sets probesDegraded, which re-probes on the next play. isItemLiked and isItemSaved's only
     * caller is those probes (scope: app/src/main/java/dev/brahmkshatriya/echo, recursive).
     */
    private suspend fun isTrackLoved(track: Track): Boolean {
        if (!api.hasUserId) return false
        ensureLiked()
        // [2026-11-09] With the last failed fetch's cause, scrubbed (fetchLiked), so the report says why. Inside the cooldown it is the
        // failure that started it: that throw can be the only report (warmLiked's own failure is never reported, and
        // CapabilityProbeFailure reports once per process). An account switch mid-fetch throws with none, as nothing failed.
        val liked = likedTrackIds ?: throw Exception("Deezer's liked list could not be fetched", likedFailure)
        return track.id in liked
    }

    // ⚠️ THE LIKED LIST IS FETCHED AT MOST ONCE PER SESSION, BY WHICHEVER ASKS FIRST (2026-10-30): a heart /
    // saved check (isTrackLoved) or an artist page (likedByArtist). The Mutex makes "once" true - before it,
    // two concurrent probes could both fetch nb=10000. A Library -> Tracks load refreshes both for free
    // (refreshLiked). Callers check hasUserId first.
    // [CORRECTED 2026-11-06] "At most once" holds for a fetch that succeeds. A failed one is retried after the cooldown below.
    // [CORRECTED 2026-12-05] Two fetches now, each shared by its askers (SharedFetch): the hearts' id set (idsFetch, song.getFavoriteIds,
    // about 68 bytes a song, revalidated by checksum against a copy on disk) and the full list (listFetch, favorite_song.getList in
    // pages of LIKED_PAGE), which only Library and the artist page need. The lock guards only the decision to start one. Why:
    // Crashlytics db925213 (1194, a 192 MB TV, ANR waiting for GC while a Deezer answer was decoded): the hearts decoded the whole
    // list in one tree, and warmLiked's fetch and a Library load at launch could do it twice at the same time.
    private val likedMutex = Mutex()

    // [2026-12-05] One running fetch shared by every asker. joinOrStart is called under likedMutex; an inactive fetch counts as none.
    // It runs in extensionScope, so an asker that is cancelled (a page closed) does not cancel it for the others. Cleared by the
    // fetch when it ends, so the result is held only by whoever awaited it. reset (setLoginUser) makes the next asker start a fetch
    // for the new account rather than join the old one's, which ends in its account check.
    private inner class SharedFetch<T>(private val block: suspend () -> T) {
        @Volatile
        private var running: CompletableDeferred<T>? = null

        fun joinOrStart(): CompletableDeferred<T> = running?.takeIf { it.isActive }
            ?: CompletableDeferred<T>().also { fetch ->
                running = fetch
                extensionScope.launch {
                    val result = runCatching { block() }
                    if (running === fetch) running = null
                    result.fold({ fetch.complete(it) }, { fetch.completeExceptionally(it) })
                }.invokeOnCompletion { cause -> if (cause != null) fetch.completeExceptionally(cause) }
            }

        fun reset() {
            running = null
        }
    }

    private val idsFetch = SharedFetch { fetchLikedIds() }
    private val listFetch = SharedFetch { fetchLiked() }

    /**
     * [2026-12-05] Called with the number of liked songs every time the list loads, for the app's deezer_liked_count Crashlytics key
     * (ExtensionLoader sets it; CrashKeys.onDeezerLikedCount). null on a throwaway instance (callApi's silent re-login), whose fetch
     * nothing reads.
     * [CORRECTED 2026-12-05] Every time the id set is applied (applyLikedIds), from either fetch.
     */
    @Volatile
    var onLikedCount: ((Int) -> Unit)? = null

    /**
     * [2026-12-05] Called with the song ids liked and unliked elsewhere (another device, the Deezer app) since the copy on disk, so
     * the app can correct hearts it has cached: ExtensionLoader sets it to Cached.setTrackLiked for each id. Not called when there is
     * no earlier copy for this account (first launch, an account switch), as there is nothing to compare. null on a throwaway instance.
     */
    @Volatile
    var onLikedChanged: ((added: Set<String>, removed: Set<String>) -> Unit)? = null

    // [2026-12-05] The checksum the gateway gave with likedTrackIds, sent back to revalidate. null = none known.
    @Volatile
    private var likedChecksum: String? = null

    // When the last fetch failed, 0 if it did not. Set only by a fetch that finished, so a cancelled one leaves the next ask free to try.
    // A login, logout or switch clears it (setLoginUser): the next account has not failed.
    @Volatile
    private var likedFailedAtMs = 0L

    // [2026-11-09] Why the last fetch failed, scrubbed (scrubbedForReport), for isTrackLoved's throw. Set and cleared with likedFailedAtMs.
    @Volatile
    private var likedFailure: Throwable? = null

    // A backward clock jump ends the cooldown early rather than stretching it.
    private fun likedCoolingDown() =
        likedFailedAtMs != 0L && System.currentTimeMillis() - likedFailedAtMs in 0 until LIKED_RETRY_MS

    // ⚠️ CHECKED AGAIN INSIDE THE LOCK, because isItemSaved and isItemLiked run together on every uncached load: the one that waited
    // out the other's failed fetch must take that failure, not make a second request. During the cooldown an ask returns with the
    // list unset, which isTrackLoved turns into a throw, so no start waits on a request known to be failing.
    // [CORRECTED 2026-12-05] Hearts need only the id set now, so this joins idsFetch, and only that. A failure of the fetch is
    // swallowed here, as before; it is recorded in likedFailure, which isTrackLoved throws.
    private suspend fun ensureLiked() {
        if (likedTrackIds != null) return
        if (likedCoolingDown()) return
        val fetch = likedMutex.withLock {
            if (likedTrackIds == null && !likedCoolingDown()) idsFetch.joinOrStart() else null
        } ?: return
        try {
            fetch.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * [2026-12-05] The liked list for Library's Tracks tab and All row: joins the running fetch or starts one, never a second request
     * alongside one. A Library load always fetches (it is the user's refresh) and ignores the cooldown, as its own request did before;
     * a failure it meets does start the cooldown for hearts. The raw failure is thrown, so the page shows it as before (a sign-in
     * prompt stays a sign-in prompt). null when the answer carried no results.data, which the tab showed as empty before.
     * Two changes from Library's own request: an account switch while it runs throws instead of showing the old account's list, and
     * a record that fails to graft is left out instead of failing the whole tab.
     * [CORRECTED 2026-12-05] Still one list for the app, now read in pages (fetchLiked). The app's own paging cannot stand in for it:
     * FeedData.loadTill stops at about 2,000 rows of a paged feed, and Play, Shuffle and play-on need the whole list.
     */
    suspend fun loadLikedForLibrary(): List<Track>? {
        val fetch = likedMutex.withLock { listFetch.joinOrStart() }
        return try {
            fetch.await()
        } catch (_: LikedAnswerMissing) {
            null
        }
    }

    /**
     * ⚠️ THE SESSION'S LIKED FETCH, STARTED BEFORE ANYTHING ASKS (2026-11-06). The 2026-11-06 capture on 1170: a first stored start
     * with no Library visit waited about 3.5 s in the track step, about 230 ms after a Library visit, whose All tab makes this same
     * request. Which part of that wait was the list and which a session renewal is not measured; this call pays both, since it
     * goes through callApi. A start that arrives first still waits for the rest of it, as DECIDED at Cached.loadMedia's checks.
     * ⚠⚠ CALLED BY ExtensionLoader's "user" delivery, NOT FROM setLoginUser. onExtensionSelected runs before the credentials arrive, and
     * callApi's silent re-login calls setLoginUser on a throwaway DeezerExtension(), whose fetch would fill a list nothing reads.
     * [CORRECTED 2026-12-29] The silent re-login no longer does (DeezerApi.sharedSignIn). The first reason stands.
     * ⚠️ NEVER AWAITED, NOTHING ESCAPES: the delivery runs inside Injectable.value() holding its mutex (the 1108 lockout path).
     * ⚠️ ONE REQUEST: repeat deliveries find the list filled, join the running fetch or land in the cooldown. A guest makes none. Android
     * Auto's cold start comes through the same delivery, so it pays this one request, earlier than its first song would have.
     * [CORRECTED 2026-12-05] It fetches the id set only (fetchLikedIds), and with a copy on disk for this account that is one 37-byte
     * "Not modified" answer when nothing changed. It no longer makes the "same request" as Library's All tab.
     */
    fun warmLiked() {
        extensionScope.launch { runCatching { if (api.hasUserId) ensureLiked() } }
    }

    // [2026-12-05] The previous copy of the set to compare a fresh one with: this session's, else the copy on disk for this account.
    private fun previousLikedIds(userId: String): Set<String>? =
        likedTrackIds?.toHashSet() ?: likedStore.read(userId)?.ids

    /**
     * [2026-12-05] THE HEARTS' ID SET, from song.getFavoriteIds (DeezerTrack.getFavoriteIds) in pages of LIKED_IDS_PAGE. The first page
     * carries the checksum of the copy on disk for this account (or this session's), and a "Not modified" answer keeps that copy: one
     * 37-byte answer at each launch when nothing changed (measured 2026-12-05, PC probe). Failure and the account check as fetchLiked.
     * The checksum is a hash of the list, not a version: it came back to its old value after a like and the matching unlike, so a set
     * that changed and changed back answers "Not modified", which is right.
     */
    // [2026-12-05] The paging, the "Not modified" answer and the store decision are readLikedIds (LikedPaging.kt), tested there.
    private suspend fun fetchLikedIds(): Set<String> {
        val askedFor = session.credentials.userId
        val memory = likedTrackIds?.toHashSet()?.let { it to likedChecksum }
        val read = try {
            readLikedIds(memory, likedStore.read(askedFor), DeezerTrack.LIKED_IDS_PAGE) { start, checksum ->
                api.getFavoriteIds(start, DeezerTrack.LIKED_IDS_PAGE, checksum).also {
                    if (session.credentials.userId != askedFor) throw DeezerAccountChangedException()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw likedFetchFailed(askedFor, e)
        }
        // No disk write when the disk copy is what was revalidated (read.store false): it is already this.
        applyLikedIds(askedFor, read.ids, read.checksum, read.previous, read.store)
        return read.ids
    }

    // [2026-12-05] likedListEnds (when a paged read is done) moved to LikedPaging.kt as pagedListEnds, tested there.

    // [2026-12-05] A fetch failure, as fetchLiked always handled it: an account switch is thrown as itself, anything else starts the
    // cooldown and is recorded for isTrackLoved. Returns what to throw.
    private fun likedFetchFailed(askedFor: String, e: Exception): Exception {
        if (e is DeezerAccountChangedException || session.credentials.userId != askedFor) return DeezerAccountChangedException()
        likedFailure = e.scrubbedForReport()
        likedFailedAtMs = System.currentTimeMillis()
        return e
    }

    /**
     * [2026-12-05] A fresh set for [userId]: kept in memory and on disk, the cooldown cleared, the count reported, and what changed since
     * [previous] passed to onLikedChanged. The artist index loses the songs unliked; it is dropped when songs were liked elsewhere, so
     * the next artist page reads the full list again (noteLiked keeps it right for likes made here).
     * Synchronized: both fetches can finish at once.
     */
    @Synchronized
    private fun applyLikedIds(userId: String, ids: Set<String>, checksum: String?, previous: Set<String>?, store: Boolean = true) {
        likedFailedAtMs = 0L
        likedFailure = null
        likedTrackIds = HashSet(ids)
        likedChecksum = checksum
        // likedChanges (LikedPaging.kt, tested there): null with nothing to compare or nothing changed, so no call.
        val changes = likedChanges(previous, ids)
        // [2026-12-05] Every apply, approved 2026-12-05. previous=null: no copy to compare (first launch, account switch, or the disk copy
        // missing), so no hook. added/removed above 0: the hook was called; the app's LIKED-SYNC lines follow.
        println(
            "GladixDeezer LIKED apply n=${ids.size} previous=${previous?.size ?: "null"} " +
                "added=${changes?.first?.size ?: 0} removed=${changes?.second?.size ?: 0} store=$store"
        )
        changes?.let { (added, removed) ->
            if (removed.isNotEmpty()) likedIndex = likedIndex?.filterNot { it.id in removed }
            if (added.isNotEmpty()) likedIndex = null
            runCatching { onLikedChanged?.invoke(added, removed) }
        }
        if (store) likedStore.write(userId, checksum, ids)
        // Every load, success only: Crashlytics keys are sticky, so a skipped write would leave an older count on the next report.
        runCatching { onLikedCount?.invoke(ids.size) }
    }

    // [2026-12-05] The copy on disk (LikedStore, LikedPaging.kt): one account's at a time, in the extension's settings. Removed on
    // sign-out and on an account switch (setLoginUser); a copy for another account is never read, as the user id is checked.
    private val likedStore = LikedStore { session.settings }

    // ONE favorite_song.getList - the request isTrackLoved always made - now fills BOTH likedTrackIds and
    // the artist page's light index (likedIndex) from the same records, which it used to discard after reading
    // SNG_ID. The index is built from the GRAFTED record (graftFavTrack) - see LikedEntry.
    // A failure still caches an empty set (and an empty index) for the session, as before - see isTrackLoved.
    // [CORRECTED 2026-11-06] It caches nothing now and starts the cooldown; see isTrackLoved and ensureLiked. An empty list from a
    // good answer is still a real answer and is kept.
    // ⚠️ A CANCELLATION NO LONGER DOES (2026-10-30): it is rethrown and nothing is cached, so a cancelled
    // first probe does not leave every heart reading "not liked" for the whole session.
    // ⚠️ DECIDED 2026-10-31: NOT REPLACED BY A SHARED TTL SNAPSHOT. Evoe c5b15279 (github.com/Doggo785/evoe, "serve
    // all likes screens from one snapshot fetch") was reviewed and NOT taken: here this one per-session fetch
    // already serves the heart and the artist page, Library loads refresh it for free (refreshLiked), and the
    // Favorite tracks tile opens the real Loved Tracks playlist, not this list. Its 10,000-likes truncation guard
    // (absent from a full page = unknown) was not taken either: not needed, and an "already liked" answer to a
    // like is already treated as success (DeezerTrack.addFavoriteTrack). Evoe 658fc80d (likes resolved after
    // playback starts) was declined at Cached.loadMedia's checks - see the note there.
    // [CORRECTED 2026-12-05] It runs in extensionScope now (listFetch), so a cancelled asker no longer cancels it. It returns the
    // grafted list, for loadLikedForLibrary, and THROWS where it used to return quietly (a failure, a missing results.data, an account
    // switch); ensureLiked swallows that as before. Each record is grafted once, for the index and for Library.
    // [CORRECTED 2026-12-05] "Library loads refresh it for free (refreshLiked)" above: Library now joins this fetch instead.
    // [CORRECTED 2026-12-05] Hearts no longer come here (fetchLikedIds does), only Library and the artist page. It reads LIKED_PAGE songs
    // a page and grafts each page before asking for the next, so the largest decoded tree is one page (about 0.9 MB of JSON), not
    // the whole list. A failure on any page fails the whole fetch: no partial list is shown or kept. favorite_song.getList ignores a
    // checksum (PC probe), so this always reads in full; it is only asked for when the user opens Library or an artist page.
    // [2026-12-05] The paging and the newest-first turn are readLikedList (LikedPaging.kt), tested there.
    private suspend fun fetchLiked(): List<Track> {
        val askedFor = session.credentials.userId
        val previous = previousLikedIds(askedFor)
        val read = try {
            readLikedList(DeezerTrack.LIKED_PAGE, { start ->
                api.getTracks(start, DeezerTrack.LIKED_PAGE).also {
                    // warmLiked makes this reachable: a user switch while it runs must not leave this account's list, or its failure, on the next one.
                    if (session.credentials.userId != askedFor) throw DeezerAccountChangedException()
                }
            }) { record -> deezerLibraryClient.graftFavTrack(record) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw likedFetchFailed(askedFor, e)
        }
        applyLikedIds(askedFor, read.ids, read.checksum, previous)
        // [2026-12-05] NEWEST LIKED FIRST, as Deezer's own app shows them (user decision 2026-12-05). The gateway answers oldest first
        // (PC probe), so readLikedList turns the list round, once, for every reader: Library's Tracks tab and All row, Play and
        // play-on, Android Auto's liked list (whose AA_DECLARED_QUEUE_CAP then keeps the newest), and the artist index below, which
        // then agrees with noteLiked putting a like made here at the top.
        likedIndex = read.tracks.mapNotNull { runCatching { LikedEntry.of(it) }.getOrNull() }
        return read.tracks
    }

    // Light index of the liked songs for the artist page - see LikedEntry. null = not fetched this session.
    // [2026-12-05] Also null after the id set showed songs liked elsewhere (applyLikedIds).
    @Volatile
    private var likedIndex: List<LikedEntry>? = null

    /**
     * The user's liked songs by [artist], in liked order (newest first, as favorite_song.getList returns
     * them), for DeezerArtistClient's "Favorite tracks" entry. Empty for a guest (no request) or no match.
     * 0 requests when the list was already fetched this session; otherwise the session's one fetch.
     * [CORRECTED 2026-12-05] Not newest first: OLDEST first. Measured with a PC probe on the gateway (125-song account):
     * favorite_song.getList returns the same order as song.getFavoriteIds, whose DATE_FAVORITE never decreases down the list,
     * and a song liked during the probe came back LAST. Whatever shows newest first does it by sorting, not from this order.
     * [CORRECTED 2026-12-05, same day] Newest first again: fetchLiked now turns the gateway's oldest-first list round, so the index
     * is in newest-liked order, the same order noteLiked keeps for likes made here.
     * [CORRECTED 2026-12-05] "The session's one fetch" is now the full list (listFetch), the one a Library load makes, so after a
     * Library visit this costs nothing. Opened first, the artist page pays that fetch (user decision 2026-12-05). A failure, or the
     * cooldown, gives an empty entry, as before.
     */
    suspend fun likedByArtist(artist: Artist): List<LikedEntry> {
        if (!api.hasUserId) return emptyList()
        if (likedIndex == null && !likedCoolingDown()) {
            val fetch = likedMutex.withLock { listFetch.joinOrStart() }
            try {
                fetch.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return likedIndex.orEmpty().filter { it.isBy(artist) }
    }

    /**
     * [2026-12-05] The liked song ids if they are loaded, else null without fetching, for radio (DeezerRadioClient's liked bias).
     */
    fun likedIdsIfLoaded(): Set<String>? = likedTrackIds

    // [2026-12-05] refreshLiked (Library's own fetch refreshing the set and index) was removed: Library joins fetchLiked instead.

    // likeItem / saveToLibrary's optimistic write, applied to the index as well as the id set. `?.` as for
    // the set: an unfetched index stays unfetched and the next real fetch gets the truth.
    // [2026-12-05] The disk copy is left as it is: its checksum no longer matches the list, so the next launch reads the set again.
    private fun noteLiked(track: Track, liked: Boolean) {
        if (liked) {
            likedTrackIds?.add(track.id)
            likedIndex = likedIndex?.let { index ->
                if (index.any { it.id == track.id }) index else listOf(LikedEntry.of(track)) + index
            }
        } else {
            likedTrackIds?.remove(track.id)
            likedIndex = likedIndex?.filterNot { it.id == track.id }
        }
    }

    override suspend fun listEditablePlaylists(track: Track?): List<Pair<Playlist, Boolean>> {
        handleArlExpiration()
        // ⚠⚠ EVERY HOP IS A `?.objOrNull()`, NOT `!!.jsonObject`, AND THE
        // DIFFERENCE IS A CRASH. Build 876 (June): IllegalArgumentException "Element class
        // JsonLiteral is not a JsonObject" from this function - the gateway answered a bare
        // literal (a `false`) where an object was expected, and `.jsonObject` throws on a
        // PRESENT value of the wrong type. `?.` would not have helped: it guards an absent key
        // only. See DeezerJson for the accessor's source and the two-helper rule.
        // ⚠️ EMPTY, NOT AN ERROR, BECAUSE EMPTY IS A REAL ANSWER HERE. This
        // feeds the add-to-playlist sheet, where "no editable playlists" is an ordinary account
        // state the UI already renders. A genuine gateway refusal still throws earlier, from
        // callApi's DeezerGatewayException - nothing real is swallowed by this.
        val dataArray = api.getPlaylists()["results"]?.objOrNull()
            ?.get("TAB")?.objOrNull()
            ?.get("playlists")?.objOrNull()
            ?.get("data")?.arrOrNull()
            ?: return emptyList()
        return dataArray.filterIsInstance<JsonObject>().mapNotNull { element ->
            val playlist = parser.run { element.toPlaylist() }
            if (playlist.isEditable) playlist to false else null
        }
    }

    override suspend fun moveTrackInPlaylist(
        playlist: Playlist,
        tracks: List<Track>,
        fromIndex: Int,
        toIndex: Int
    ) {
        handleArlExpiration()
        val idArray = tracks.map { it.id }.toMutableList()
        idArray.add(toIndex, idArray.removeAt(fromIndex))
        api.updatePlaylistOrder(playlist.id, idArray)
    }

    override suspend fun isItemSaved(item: EchoMediaItem): Boolean {
        if (item is Track && item.type == Track.Type.Podcast) return false
        return when (item) {
            is Album -> {
                if (item.type == Album.Type.Show) {
                    getIsItemSaved(api::getShows, "SHOW_ID", item.id)
                } else {
                    getIsItemSaved(api::getAlbums, "ALB_ID", item.id)
                }
            }

            is Playlist -> {
                getIsItemSaved(api::getPlaylists, "PLAYLIST_ID", item.id)
            }

            is Track -> {
                // The loved list IS the saved state for a track, so this reads the shared
                // session set rather than re-fetching it. See [isTrackLoved] for why that
                // matters on the playback path. Non-Track branches are untouched: each of them
                // hits a DIFFERENT endpoint (favorite_album/show/playlist) with no session cache,
                // and none of them has produced a report.
                isTrackLoved(item)
            }

            else -> false
        }
    }

    private suspend fun getIsItemSaved(
        getItems: suspend () -> JsonObject,
        idKey: String,
        itemId: String
    ): Boolean {
        // objOrNull/arrOrNull rather than .jsonObject/.jsonArray: a literal here means the same
        // thing as an absent key - we cannot tell, so the item is not saved. See DeezerJson.
        val dataObject = getItems()["results"].objOrNull()
        val dataArray = if (idKey == "SNG_ID") {
            dataObject?.get("data")?.arrOrNull() ?: return false

        } else {
            dataObject?.get("TAB")?.objOrNull()
                ?.values?.firstOrNull()?.objOrNull()
                ?.get("data")?.arrOrNull() ?: return false
        }
        return dataArray.any { item ->
            val id = item.jsonObject[idKey]?.jsonPrimitive?.content
            id == itemId
        }
    }

    override suspend fun saveToLibrary(item: EchoMediaItem, shouldSave: Boolean) {
        refuseEpisode(item, "Saving a podcast episode")
        handleArlExpiration()
        when (item) {
            is Album -> {
                if (item.type == Album.Type.Show) {
                    if (shouldSave) api.addFavoriteShow(item.id) else api.removeFavoriteShow(
                        item.id
                    )
                } else {
                    if (shouldSave) api.addFavoriteAlbum(item.id) else api.removeFavoriteAlbum(
                        item.id
                    )
                }

            }

            is Playlist -> {
                if (shouldSave) api.addFavoritePlaylist(item.id) else api.removeFavoritePlaylist(item.id)
            }

            is Track -> {
                // ⚠⚠ THE SAME OPTIMISTIC WRITE likeItem DOES, AND NOW IT IS
                // LOAD-BEARING RATHER THAN TIDY. isItemSaved reads [isTrackLoved]'s shared set, so a
                // save made here must be visible to it immediately - otherwise the host writes a
                // MediaState.Loaded carrying the PRE-SAVE value and the next heart/library read comes
                // back stale, which is the 2026-10-23 defect Cached.setTrackLiked closed arriving
                // through the save path instead.
                // ⚠️ BEFORE THE CALL, MIRRORING likeItem EXACTLY: addFavoriteTrack
                // swallows ERROR_DATA_EXISTS ("already in Loved Tracks") as success, and on that path
                // the set must already say loved. See DeezerTrack.addFavoriteTrack.
                // ⚠️ `?.` - no set, no write. An unfetched set stays unfetched and
                // the next real fetch gets the truth from the server; inventing one here would mean
                // answering "not loved" for every other track in the account.
                if (shouldSave) {
                    noteLiked(item, true)
                    api.addFavoriteTrack(item.id)
                } else {
                    noteLiked(item, false)
                    api.removeFavoriteTrack(item.id)
                }
            }

            else -> {}
        }
    }

    //<============= Search =============>

    private val deezerSearchClient by lazy { DeezerSearchClient(this, api, extensionScope, history, parser) }

    override suspend fun quickSearch(query: String): List<QuickSearchItem.Query> = deezerSearchClient.quickSearch(query)

    // ⚠⚠ `item` IS DELIBERATELY UNUSED. THIS IS NOT AN OVERSIGHT — NO PER-ENTRY DELETION METHOD IS KNOWN.
    // The interface promises "deletes a quick search item"; this calls user.clearSearchHistory (via
    // api.deleteSearchHistory -> DeezerSearch.deleteSearchHistory, USER_ID only), which wipes the ACCOUNT'S
    // ENTIRE search history. That is a contract violation, and it is upstream Echo's code — unmodified here
    // since 8f4c2f29 imported the extension from a submodule — so it is a candidate to send upstream rather
    // than only carry.
    //
    // VERIFIED, TWO SOURCES, BOTH FOUND NOTHING (2026-09-10), per the open-source-verification rule:
    //   • deezer-py (RemixDev/deezer-py, deezer/gw.py) implements NO search-history methods at all — no add,
    //     no clear, no per-entry delete.
    //   • dzr (yne/dzr, the `dzr` script) implements none either.
    //   • This tree knows exactly two: user.addEntryInSearchHistory and user.clearSearchHistory.
    // Gemini independently reached the same conclusion, so this is two searches finding nothing rather than
    // one — which is weak evidence of absence, but it is the evidence there is.
    //
    // ⚠️ THE OPEN END, SO NOBODY RE-DERIVES IT: deezer.com's own UI DOES offer removing individual
    // entries, so an endpoint presumably exists — its NAME is simply unverified. A browser-devtools capture
    // of the kind that recovered the smarttracklist GraphQL query would close this. Do not guess a method
    // name; the gateway is not enumerable and a wrong guess fails silently as an empty result.
    //
    // WHAT THE UI DOES ABOUT IT MEANWHILE: the per-row ✕ that called this was removed on 2026-09-10 — it
    // appeared on Query AND Media rows and promised per-item removal on both. Clearing now lives on the
    // search overlay's overflow menu, confirmed, where the affordance matches the behaviour. See
    // search_mic_menu_white.xml.
    override suspend fun deleteQuickSearch(item: QuickSearchItem) = api.deleteSearchHistory()

    override suspend fun loadSearchFeed(query: String): Feed<Shelf> =
        deezerSearchClient.loadSearchFeed(query, shelf, isUserInitiated = true)

    // The two-arg form is the one non-user callers reach; the one-arg form above keeps the old meaning
    // (a user typed it) so no existing caller changes behaviour by omission.
    override suspend fun loadSearchFeed(query: String, isUserInitiated: Boolean): Feed<Shelf> =
        deezerSearchClient.loadSearchFeed(query, shelf, isUserInitiated)

    /**
     * ⚠️ A MISSING SECTION TITLE IS NOT A REASON TO DROP THE SECTION. Until 2026-09-07 this required
     * `section.title` and returned null without it, which discarded the entire page: the device capture of
     * channels/module/46b377f1 shows ONE section, `title=<null>`, layout=grid, holding 25 playlist items
     * of which all 25 parse with the existing code. The items were never the problem — the header was.
     * That is also why the four /channels/module/<uuid> Home rows opened to nothing.
     *
     * TITLE FALLBACK, in order, each level giving something the previous one cannot:
     *   1. section["title"] — per-section, the only level that can distinguish two sections of one page.
     *      Null on module pages; present on multi-section channel pages, which is who it is for.
     *   2. results["title"] — the PAGE title (resultsKeys carries one even when the section does not).
     *      For a module page this is the label Deezer is showing today.
     *   3. "" — render with NO header rather than dropping. FeedType emits a Header for every Shelf.Lists,
     *      and HeaderViewHolder does `title.isVisible = feed.title.isNotEmpty()`, so a blank title is an
     *      invisible header row followed by the items. Content survives; only decoration is lost.
     * Deliberately NOT a level: the caller's own shelf title from Home. It is the most stable string we
     * hold, but channelFeed is reached through a `more` Feed lambda that does not carry it, so plumbing it
     * through would mean threading a display string down two layers for a case level 2 already covers.
     * Worth revisiting only if a module page turns up with no page title either.
     *
     * ⚠️ THE ID DOES NOT COME FROM THE TITLE. section_id, else module_id, else the target. Module labels
     * ROTATE — 46b377f1 was "Summer in slow-mo" days before it was "Hello, sunshine" — so a title-derived
     * id would change under the same content, and two untitled sections sharing a page title would collide
     * on one cache key in Cached.getFeedShelf.
     */
    suspend fun channelFeed(target: String): List<Shelf> {
        val jsonObject = api.page(target.substringAfter("/"))
        // ⚠️ THESE TWO WERE `!!` UNTIL 2026-09-07 AND THE SECOND ONE CRASHED THE APP. `target` is not one
        // endpoint, it is four families, and /artist/<id> is an ARTIST endpoint with no "sections" key at
        // all — the retraced NPE (build 1077 mapping, pg_map_id 9d7725eb…, frame nm0.a:127). Returning an
        // empty list instead is what makes an unhandled family DEGRADE rather than throw: the caller's
        // `more` treats an empty fetch as "use the row's own items", so the arrow behaves exactly as it
        // does with the fetch branch off. See the note at DeezerParser.toShelfItemsList's `more`.
        // ⚠️ PERMANENT, NOT A TEMPORARY DIAGNOSTIC — same carve-out as the two DROP lines, and for the
        // same reason. The `more` fallback in DeezerParser.toShelfItemsList makes a failed fetch look
        // EXACTLY like a successful one (the row's own items appear either way), which is right for users
        // and blinding for us: a family that quietly degrades is indistinguishable from one that works.
        // A silent degradation is how "Made for you" went unnoticed for months. These fire ONLY on the
        // failure path, so a working family is silent and a healthy session prints nothing.
        val channelPageResults = jsonObject["results"] as? JsonObject ?: run {
            println("GladixDeezer FALLBACK target=$target reason=no-results rootKeys=${jsonObject.keys}")
            return emptyList()
        }
        val channelSections = channelPageResults["sections"] as? JsonArray ?: run {
            // keys= is the field that earns this line: it names what the page DID return, which is the
            // whole question for /channels/new and for any family nobody has captured.
            println(
                "GladixDeezer FALLBACK target=$target reason=no-sections " +
                    "resultsKeys=${channelPageResults.keys}"
            )
            return emptyList()
        }
        val pageTitle = channelPageResults["title"]?.jsonPrimitive?.contentOrNull
        return supervisorScope {
            channelSections.map { section ->
                async(Dispatchers.Default) {
                    parser.run {
                        val obj = section.jsonObject
                        // An EMPTY title falls back too (2026-11-02, as upstream 43998ca), not only an absent or null one.
                        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                            ?: pageTitle.orEmpty()
                        val id = obj["section_id"]?.jsonPrimitive?.contentOrNull
                            ?: obj["module_id"]?.jsonPrimitive?.contentOrNull
                            ?: target
                        // Recursive by design: a channel page's rows get fetching arrows too when they
                        // carry a target. See toShelfItemsList's depth note — bounded by Deezer's graph,
                        // not by us.
                        section.toShelfItemsList(title, id) { t -> channelFeed(t) }
                    }
                }
            }.awaitAll().filterNotNull().also { shelves ->
                // Third distinct cause: the page WAS section-shaped and still yielded nothing, i.e. the
                // sections parsed to zero items. Distinguishing it from the two above is what separates
                // "we asked the wrong endpoint" from "we asked the right one and cannot read it".
                if (shelves.isEmpty() && channelSections.isNotEmpty()) println(
                    "GladixDeezer FALLBACK target=$target reason=no-section-parsed " +
                        "sections=${channelSections.size}"
                )
            }
        }
    }

    //<============= Play =============>

    private val deezerTrackClient by lazy { DeezerTrackClient(this, api, parser) }

    override suspend fun loadStreamableMedia(streamable: Streamable, isDownload: Boolean): Streamable.Media = deezerTrackClient.loadStreamableMedia(streamable)

    override suspend fun loadTrack(track: Track, isDownload: Boolean): Track = deezerTrackClient.loadTrack(track)

    override suspend fun loadFeed(track: Track): Feed<Shelf> = loadFeed(track.artists.first())

    //<============= Radio =============>

    // [2026-12-05] With the liked id set for radio's liked bias, read without fetching (likedIdsIfLoaded).
    private val deezerRadioClient by lazy { DeezerRadioClient(api, parser, ::likedIdsIfLoaded) }

    override suspend fun loadTracks(radio: Radio): Feed<Track> = deezerRadioClient.loadTracks(radio)

    override suspend fun radio(item: EchoMediaItem, context: EchoMediaItem?): Radio = deezerRadioClient.radio(item, context)

    /**
     * ⚠⚠ `isShareable = false` IS SET HERE, AND THE BLANKET-FALSE IS CORRECT FOR A REASON THAT
     * LOOKS WRONG FROM THE OUTSIDE. It is NOT that radio is unshareable in principle - Deezer's
     * editorial radios have real `deezer.com/radio/<id>` URLs. It is that EVERY Radio THIS EXTENSION
     * CONSTRUCTS CARRIES A DIFFERENT ENTITY'S ID, so there is no correct URL to return:
     *
     *   WHERE BUILT                          WHAT `id` ACTUALLY IS
     *   DeezerParser.toRadio ("flow")        a flow id - personal to the account
     *   DeezerRadioClient, is Artist         THE ARTIST'S id
     *   DeezerRadioClient, is Album          A RANDOMLY CHOSEN SEED TRACK'S id
     *                                        (randomTracksFromSongs(.., 8).first())
     *   DeezerRadioClient, is Playlist       A RANDOMLY CHOSEN SEED TRACK'S id
     *   DeezerRadioClient.asTrackRadio       the seed track's id
     *
     * Three of the five hold an id of a DIFFERENT TYPE than the thing being shared, and two of those
     * are RANDOM - build the same album radio twice and `id` differs, so even a wrong-but-stable URL
     * is not available. That table is the evidence; do not revert this line without re-reading it.
     *
     * ⚠⚠ THE RANDOMNESS IS WORSE THAN "RANDOM" - IT IS ACCOUNT-DEPENDENT. Verified at
     * DeezerRadioClient.randomTracksFromSongs: it `shuffled()`s, then prefers LIKED tracks -
     * all-liked if there are >= 8, liked plus a random fill if fewer, pure random if none. The
     * Radio's id is the FIRST of that list. So the id varies with the draw AND with which tracks
     * THIS ACCOUNT has loved: TWO USERS SHARING THE SAME ALBUM RADIO WOULD PRODUCE DIFFERENT URLS.
     * That kills the last fallback - there is not even a per-user-stable link to offer.
     *
     * ⚠️ AND "A RADIO'S id IS THE WRONG ENTITY'S" HAS ALREADY COST ONE SILENT BUG, so this
     * is the SECOND consequence of a known property rather than a fresh reading. Deezer's own seed
     * filter at DeezerRadioClient:120-124 is gated `if (kind == RadioKind.TRACK)` and compares
     * `it.id != radio.id`; for an ARTIST radio that would compare a TRACK id against an ARTIST id
     * and never match, filtering nothing. It is gated out today, so the gate is load-bearing -
     * widening it to other kinds would resurrect a never-matching comparison.
     *
     * ⚠️ SO THE TODO IN onShare IS IMPRECISE, NOT WRONG. "Does not exist" is false about
     * Deezer and true about us. The accurate statement is: NO Radio THIS EXTENSION CONSTRUCTS
     * CORRESPONDS TO A SHAREABLE DEEZER ENTITY.
     *
     * ⚠⚠ WHAT WOULD MAKE THIS WRONG, AND WHAT TO DO THEN: DeezerParser's item dispatch handles
     * playlist/album/song/artist/show/episode/flow and has NO "radio" BRANCH, so Deezer's real radio
     * entities never become Radio objects at all - they fall to `else -> null`. IF THAT BRANCH IS EVER
     * ADDED, those radios WOULD be shareable, and the fix is to make this CONDITIONAL ON kind()
     * rather than to revert the line.
     *
     * ⚠️ WHY HERE RATHER THAN AT THE SEVEN CONSTRUCTION SITES: this is the chokepoint every
     * Radio passes through before the flag is read. Cached.loadMedia -> loadItem -> `is Radio ->
     * getAs<RadioClient> { loadRadio(item) }`, and Cached computes
     * `showShare = new.isShareable && extension.isClient<ShareClient>()` from THAT result. One line
     * covers every construction path, including ones not written yet; seven copies could drift.
     *
     * ⚠️ ONE COSMETIC RESIDUAL, RECORDED SO IT IS NOT REPORTED AS NEW: MediaMoreBottomSheet
     * shows a PLACEHOLDER share button before the load completes, keyed on the UNLOADED item's
     * isShareable, which is still the `true` default. It is built by placeholderButton with
     * `enabled = false`, so it is a brief DISABLED flash that resolves when the loaded state lands.
     * Not tappable, so it cannot reach onShare. Not worth chasing.
     *
     * THE BUG THIS FIXED, so the cost of reverting is concrete: a Deezer Flow item appears in feeds
     * (DeezerParser's "flow" dispatch), long-press opened MediaMoreBottomSheet, showShare was true,
     * and tapping Share reached onShare's `is Radio -> TODO(...)`. That throws NotImplementedError,
     * which runCatching DOES catch (it catches Throwable, and Error is not Exception) - so it
     * surfaced as an error snackbar rather than a crash. Live and user-reachable, not latent.
     */
    override suspend fun loadRadio(radio: Radio): Radio = radio.copy(isShareable = false)

    //<============= Lyrics =============>

    private val deezerLyricsClient by lazy { DeezerLyricsClient(this, api) }

    override suspend fun loadLyrics(lyrics: Lyrics): Lyrics = lyrics

    override suspend fun searchTrackLyrics(clientId: String, track: Track): Feed<Lyrics> = deezerLyricsClient.searchTrackLyrics(track)

    //<============= Album =============>

    private val deezerAlbumClient by lazy { DeezerAlbumClient(this, api, parser) }

    override suspend fun loadFeed(album: Album): Feed<Shelf> = loadFeed(album.artists.first())

    override suspend fun loadAlbum(album: Album): Album = deezerAlbumClient.loadAlbum(album)

    override suspend fun loadTracks(album: Album): Feed<Track> = deezerAlbumClient.loadTracks(album)

    //<============= Playlist =============>

    private val deezerPlaylistClient by lazy { DeezerPlaylistClient(this, api, parser) }

    override suspend fun loadFeed(playlist: Playlist): Feed<Shelf>? = deezerPlaylistClient.getShelves(playlist)

    override suspend fun loadPlaylist(playlist: Playlist): Playlist = deezerPlaylistClient.loadPlaylist(playlist)

    override suspend fun loadTracks(playlist: Playlist): Feed<Track> = deezerPlaylistClient.loadTracks(playlist)

    //<============= Artist =============>

    private val deezerArtistClient by lazy { DeezerArtistClient(this, api, parser) }

    override suspend fun loadFeed(artist: Artist): Feed<Shelf> = deezerArtistClient.getShelves(artist)

    override suspend fun loadArtist(artist: Artist): Artist = deezerArtistClient.loadArtist(artist)

    override suspend fun isFollowing(item: EchoMediaItem): Boolean = deezerArtistClient.isFollowing(item)

    override suspend fun getFollowersCount(item: EchoMediaItem): Long? = deezerArtistClient.getFollowersCount(item)

    override suspend fun followItem(item: EchoMediaItem, shouldFollow: Boolean) {
        if (shouldFollow) api.followArtist(item.id) else api.unfollowArtist(item.id)
    }

    //<============= Login =============>

    override suspend fun getCurrentUser(): User {
        val userList = api.makeUser()
        return userList.firstOrNull() ?: throw Exception("Login failed: could not retrieve user after authentication")
    }

    /**
     * ⚠️ THE USER WHOSE ARL MAY BE SENT TO A TV (2026-10-31), or null when there is none to send. Called by
     * TvPairingFragment before it posts; the returned user's `arl` extra is what goes to the pairing worker,
     * so a null here means NOTHING is posted.
     * Validated with deezer.getUserData on the LIVE session (which may hold an ARL renewed since the user was
     * stored): USER_ID must be present and not "0" - a dead ARL is served as a guest, see DeezerApi.hasUserId.
     * If that fails and email/pass are stored, logs in again silently with them, as callApi's CSRF branch
     * does, unless Deezer already refused them this session (DeezerSession.credentialsRejected). Either
     * success is saved over the stored user through DeezerSession.onUserRenewed.
     * [CORRECTED 2026-10-31] The live-session check above was NOT enough, and 1158 proved it: that request carries
     * the phone's logged-in sid, so it passed with an ARL that was dead on its own, and the TV came up as a guest.
     * Every user returned now ALSO passes DeezerApi.userIdForArl - the TV's own ARL-only test - for THE SAME
     * account: first the live session's ARL, then the ARL from a silent email/password re-login. Nothing else
     * is ever sent.
     * Never throws except on cancellation: every failure is a null, and the caller opens the sign-in screen.
     * [2026-11-02] [allowRelogin] = false skips the silent email/password re-login, so linking never signs the phone
     * in again. TvPairingFragment passes false: a phone with a stored password now sends that to the TV instead of
     * relying on its own ARL, and the ARL beside it is only for TVs on older builds.
     */
    suspend fun userForPairing(allowRelogin: Boolean = true): User? {
        fun User?.isReal() = this != null && !extras["arl"].isNullOrEmpty() &&
            extras["user_id"].let { !it.isNullOrBlank() && it != "0" }
        suspend fun User.worksOnTv() = api.userIdForArl(extras["arl"].orEmpty()) == extras["user_id"]
        val live = try {
            api.makeUser().firstOrNull()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (live.isReal() && live!!.worksOnTv()) return live.also { session.notifyUserRenewed(it) }
        if (!allowRelogin) return null
        val creds = session.credentials
        if (creds.email.isEmpty() || creds.pass.isEmpty() || session.credentialsRejected) return null
        val renewed = try {
            passwordLogin(creds.email, creds.pass).firstOrNull()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (!renewed.isReal() || !renewed!!.worksOnTv()) return null
        setLoginUser(renewed)
        session.notifyUserRenewed(renewed)
        return renewed
    }

    override val webViewRequest = object : WebViewRequest.Headers<List<User>> {
        /**
         * ⚠⚠ THE ARL IS TAKEN AFTER LOGIN, NOT FROM THE LOGIN CALL (2026-10-31). It used to come from the cookie
         * header of the intercepted deezer_userAuth request - and Android-Request-Inspector-WebView 1.1.4 fills
         * that header from CookieManager when the request is INTERCEPTED, i.e. before it is sent
         * (WebViewRequest.create, WebViewRequest.kt:55-59). The jar is wiped when the WebView starts
         * (WebViewUtils.configure), so what was saved was the anonymous ARL the login page had set; the logged-in
         * ARL only arrives on that call's response. The phone kept working on the captured sid, which the login
         * call logs in, so nothing showed it - until a TV, which has only the ARL, came up as a guest (1158,
         * reproduced with a fresh sign-in).
         * Now [interceptUrlRegex] also takes the navigation to [stopUrlRegex] (the account page), whose cookie
         * header is the jar after login, and the ARL and sid come from the LAST captured request carrying both.
         * Email and password come from the deezer_userAuth body when there is one, and are blank otherwise - a
         * Google/Apple/Facebook sign-in has no password, and its body made the old `!!` throw.
         */
        override suspend fun onStop(requests: List<NetworkRequest>): List<User> {
            if (requests.isEmpty()) throw Exception("Login failed: no auth request intercepted — try logging in again")
            val withCookies = requests.lastOrNull {
                extractCookieValue(it.headers, "arl") != null && extractCookieValue(it.headers, "sid") != null
            } ?: run {
                if (requests.all { it.headers.isEmpty() }) throw Exception("Ignore this")
                throw Exception("Failed to retrieve ARL and SID from cookies")
            }
            val arl = extractCookieValue(withCookies.headers, "arl")!!
            val sid = extractCookieValue(withCookies.headers, "sid")!!
            // [2026-12-29] As in onLogin: a failure, a cancellation included, puts back the login that was in use (DeezerSession.startTry).
            val signInTry = session.startTry()
            try {
                session.updateCredentials(arl = arl, sid = sid)
                val credJObj = requests.firstOrNull { it.url.contains("deezer_userAuth") }?.body
                    ?.let { body -> runCatching { api.decodeJson(body.decodeToString()) }.getOrNull() }
                val mail = credJObj?.get("MAIL")?.jsonPrimitive?.contentOrNull.orEmpty()
                val pass = credJObj?.get("PASSWORD")?.jsonPrimitive?.contentOrNull.orEmpty()
                session.updateCredentials(email = mail, pass = pass)
                // [2026-11-11] Marked as a web login, before makeUser so the user it builds carries it (DeezerSession.loginSource):
                // a refused silent re-login with this PASSWORD then renews from the ARL (DeezerApi.reloginWithStoredPassword).
                session.loginSource = DeezerSession.LOGIN_SOURCE_WEB
                return api.makeUser(mail, pass).also { session.keepTry(signInTry) }
            } catch (e: Throwable) {
                session.undoTry(signInTry)
                throw e
            }
        }

        override val initialUrl = "https://www.deezer.com/login?redirect_type=page&redirect_link=%2Faccount%2F".toGetRequest(
            mapOf(
                Pair(
                    "user-agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.36"
                )
            )
        )

        // The login call (for the typed email and password) AND the account page navigation that ends the flow (for
        // the cookie jar after login) - see onStop.
        override val interceptUrlRegex =
            "https://www\\.deezer\\.com/(ajax/gw-light\\.php\\?method=deezer_userAuth.*|account/.*)".toRegex()

        override val stopUrlRegex = "https://www\\.deezer\\.com/account/.*".toRegex()

        // Case-insensitive header lookup: the inspector library writes "cookie", but WebViewUtils'
        // shouldOverrideUrlLoading path (main-frame navigations, like the account page) writes "Cookie". Matched on
        // whole cookie names, so "arl=" cannot match inside another cookie's name.
        private fun extractCookieValue(data: Map<String,String>, key: String): String? {
            val header = data.entries.firstOrNull { it.key.equals("cookie", ignoreCase = true) }?.value ?: return null
            return header.split(";").map { it.trim() }
                .firstOrNull { it.startsWith("$key=") }
                ?.substringAfter("$key=")
                ?.takeIf { it.isNotEmpty() }
        }
    }

    override val forms: List<LoginClient.Form> = listOf(
        LoginClient.Form(
            key = "userPass",
            label = "E-Mail and Password",
            icon = LoginClient.InputField.Type.Email,
            inputFields = listOf(
                LoginClient.InputField(
                    type = LoginClient.InputField.Type.Email,
                    key = "email",
                    label = "E-Mail",
                    isRequired = true,
                ),
                LoginClient.InputField(
                    type = LoginClient.InputField.Type.Password,
                    key = "pass",
                    label = "Password",
                    isRequired = true
                )
            )
        ),
        LoginClient.Form(
            key = "manual",
            label = "ARL",
            icon = LoginClient.InputField.Type.Misc,
            inputFields = listOf(
                LoginClient.InputField(
                    type = LoginClient.InputField.Type.Misc,
                    key = "arl",
                    label = "ARL",
                    isRequired = false,
                )

            )
        )
    )

    override suspend fun onLogin(key: String, data: Map<String, String?>): List<User> {
        // [2026-11-11] A login the user made here, by form or ARL: not a web login (DeezerSession.loginSource). Cleared before the
        // login so makeUser builds the user unmarked; put back if it fails, or the account still signed in would lose its mark
        // and the next renewal would save it over the stored user without it.
        // [2026-12-29] The whole login is put back now, the source with it, also when the user backs out (DeezerSession.startTry).
        val signInTry = session.startTry()
        session.loginSource = ""
        try {
            val users = if (data["email"] != null && data["pass"] != null) passwordLogin(data["email"]!!, data["pass"]!!)
            else arlLogin(data["arl"] ?: "")
            session.keepTry(signInTry)
            return users
        } catch (e: Throwable) {
            session.undoTry(signInTry)
            throw e
        }
    }

    /**
     * [2026-11-11] The email/password login, split out of onLogin unchanged so the SILENT re-logins (DeezerApi.callApi's CSRF
     * branch, DeezerApi.reloginWithStoredPassword, userForPairing) can run it without onLogin clearing the login's source:
     * a web login re-logged in silently stays marked as one.
     */
    suspend fun passwordLogin(email: String, password: String): List<User> {
        session.updateCredentials(email = email, pass = password)

        api.getArlByEmail(email, password, 3)
        val userList = api.makeUser(email, password)
        // ⚠⚠ CLEARED HERE AS WELL AS IN setLoginUser, AND THE DUPLICATION IS THE FIX.
        // setLoginUser is the CANONICAL clear, but it is driven by the host's DB flow
        // (ExtensionLoader combines db.currentUsersFlow), so on the USER-INITIATED login path it
        // fires LATER: onLogin returns -> afterLogin writes Room -> the flow emits -> only then
        // setLoginUser. In that window the latch is still set and handleArlExpiration would
        // short-circuit on credentials that were JUST accepted - a spurious sign-in prompt, and a
        // reachable one if AA rebuilds a browse root while someone re-logs in on the phone.
        // Same asynchrony the May work hit, and the same remedy it used: a synchronous write in
        // onLogin beside the existing updateCredentials.
        // ⚠️ AFTER success, never at entry: a FAILED attempt must leave a still-valid latch
        // alone. Nothing above this line can be reached if getArlByEmail threw.
        // The silent re-login path needs none of this - callApi's CSRF branch calls setLoginUser
        // directly and synchronously, and `session` is a singleton, so it clears immediately.
        session.setCredentialsRejected(false)
        return userList
    }

    private suspend fun arlLogin(arl: String): List<User> {
        session.updateCredentials(arl = arl)
        api.getSid()
        val userList = api.makeUser()
        // [2026-12-30] A dead ARL gets a guest from Deezer, not an error, and the guest used to be saved as the current account. The same
        // test as a TV link's (LoginViewModel.onSmartLoginComplete, since 1158). onLogin puts the earlier login back. Only here: a guest
        // that is already saved, and an empty field, are left as they were.
        if (arl.isNotBlank() && userList.any { it.id.isBlank() || it.id == "0" }) throw DeezerDeadArlException()
        userList.firstOrNull()?.extras?.let { extras ->
            session.updateCredentials(
                token = extras["token"] ?: "",
                userId = extras["user_id"] ?: "",
                licenseToken = extras["license_token"] ?: "",
                sid = extras["sid"] ?: ""
            )
        }
        // Same reasoning as the email/pass branch above - a successful ARL login proves the
        // stored credentials work, so the refusal latch must not outlive it.
        session.setCredentialsRejected(false)
        return userList
    }

    private var deliveredAccount: String? = null

    override fun setLoginUser(user: User?) {
        // [2026-11-06] Only when the account changes. ExtensionLoader delivers the same user again whenever its list re-emits, which
        // would drop what warmLiked just fetched and cost the next miss the wait it exists to remove. What this clear is for, a
        // login, logout or switch never showing the previous account's list (below), is unaffected.
        // ⚠️ AGAINST THE LAST DELIVERY, NOT session.credentials: onLogin writes the new userId there first, so a switch would match.
        val account = user?.extras?.get("user_id")
        if (account != deliveredAccount) {
            val previousAccount = deliveredAccount
            deliveredAccount = account
            likedFailedAtMs = 0L
            likedFailure = null
            likedTrackIds = null
            // Plain assignment, no fetch (the 1108 rule): the next isTrackLoved / likedByArtist refetches.
            likedIndex = null
            // [2026-12-05] So the next asker starts a fetch for this account rather than joining the previous one's, which ends in
            // fetchLiked's account check. Plain assignment, as above.
            // [CORRECTED 2026-12-05] Both shared fetches now (idsFetch, listFetch), and the checksum that went with the set.
            idsFetch.reset()
            listFetch.reset()
            likedChecksum = null
            // [2026-12-05] The previous account's copy on disk goes on sign-out (user null) and on a switch. Not on the first delivery
            // of a process (deliveredAccount still null), which is this account's own launch, nor on callApi's throwaway instance,
            // which starts with deliveredAccount null too. A settings write, which cannot throw out of here (LikedStore.clear).
            if (previousAccount != null) likedStore.clear()
        }
        // A plain assignment that cannot throw, and NOTHING ELSE for the loved id here: the fetch is lazy,
        // from an owned playlist's open (lovedTracksIdOrNull). A network call in this
        // function is the 1108 lockout.
        // Cleared so a login, logout or user switch never shows the previous account's list.
        lovedTracksId = null
        // THE ONLY PLACE THE REFUSAL LATCH IS CLEARED, and it covers both directions: a successful
        // login (new credentials, so the old refusal is stale) and a logout (nothing left to refuse).
        // Chosen over onLogin because this is the chokepoint the host drives - it runs on login, on
        // logout, and on a user switch, whereas onLogin misses the last two.
        session.setCredentialsRejected(false)
        // [2026-11-11] The delivered login's source (DeezerSession.loginSource): a web login stored with the marker stays one
        // across cold starts and account switches; a logout or an unmarked login clears it.
        session.loginSource = user?.extras?.get(DeezerSession.LOGIN_SOURCE_KEY).orEmpty()
        // The ARL latch too (2026-11-01): it was never cleared outside the email/password CSRF branch, so an ARL-only
        // session that latched (the TV) stayed "login required" after a fresh Link to device until the process died.
        session.isArlExpired(false)
        // RECOMMENDATION_COUNTRY is per account, so the "already pushed" memo cannot survive a user
        // switch or a logout - see DeezerSession.lastSentCountry.
        session.setLastSentCountry(null)
        if (user != null) {
            session.updateCredentials(
                arl = user.extras["arl"] ?: "",
                sid = user.extras["sid"] ?: "",
                token = user.extras["token"] ?: "",
                userId = user.extras["user_id"] ?: "",
                licenseToken = user.extras["license_token"] ?: "",
                email = user.extras["email"] ?: "",
                pass = user.extras["pass"] ?: ""
            )
        } else {
            session.updateCredentials(
                arl = "",
                sid = "",
                token = "",
                userId = "",
                licenseToken = "",
                email = "",
                pass = ""
            )
        }
    }

    //<============= Share =============>

    override suspend fun onShare(item: EchoMediaItem): String {
        return when (item) {
            is Track -> "https://www.deezer.com/track/${item.id}"
            is Artist -> "https://www.deezer.com/artist/${item.id}"
            //is EchoMediaItem.Profile.UserItem -> "https://www.deezer.com/profile/${item.id}"
            is Album -> "https://www.deezer.com/album/${item.id}"
            is Playlist -> "https://www.deezer.com/playlist/${item.id}"
            // ⚠️ [CORRECTED] "Does not exist" IS FALSE ABOUT DEEZER AND TRUE ABOUT US. Deezer
            // has real deezer.com/radio/<id> URLs for its editorial radios; what does not exist is a
            // Radio OF OURS that carries such an id - every one holds an artist id or a (sometimes
            // random) seed track id. Full table at loadRadio.
            // ⚠️ NOW UNREACHABLE FROM THE UI: loadRadio sets isShareable = false, so showShare
            // is false for every Radio and the Share button never appears. Kept as a TODO rather than
            // deleted because it is still the honest answer for a direct caller, and because it must
            // be revisited together with loadRadio if a "radio" branch is ever added to the parser.
            is Radio -> TODO("Does not exist")
        }
    }

    //<============= Tracking =============>

    // [2026-12-25] DECLINED (the user's decision): saving an episode's position when the user moves to another song while it is
    // still playing. Nobody has asked for it. Known gaps, read from the code, not seen on a device: only a pause or a seek saves
    // (onPlayingStateChanged below), so leaving a playing episode saves nothing; and an episode that starts at 0:00 and buffers, or
    // is paused at once, can save 0 over the real position. The proposal: save the last known position plus the time since from
    // here, never in the first 10 s, and start an episode left within 30 s of its end from the beginning.
    // Reopen if a podcast user reports a position that was not kept.
    override suspend fun onTrackChanged(details: TrackDetails?) {}

    override suspend fun getMarkAsPlayedDuration(details: TrackDetails): Long = 30000L

    override suspend fun onMarkAsPlayed(details: TrackDetails) {
        if (log) api.log(details.track)
    }

    override suspend fun onPlayingStateChanged(details: TrackDetails?, isPlaying: Boolean) {
        val track = details?.track
        if (track?.type == Track.Type.Podcast && !isPlaying) {
            api.bookmarkEpisode(
                track.id,
                details.currentPosition.div(1000),
                details.totalDuration?.div(1000)?.toDouble() ?: 0.0
            )
        }
    }

    //<============= Utils =============>

    /**
     * ⚠⚠ A GUARD WAS NEARLY SHIPPED HERE AND WOULD HAVE COMPILED AND NEVER FIRED. Recorded
     * because the thing that pointed at this function was a RECORD ENTRY, and the entry was right
     * about the gap it described and wrong about where the fix went. Tracing the caller is what
     * caught it: makeUser() calls callApi("deezer.getUserData") and never getArlByEmail, so the
     * exception the guard would have caught cannot arrive on this path. A citation naming a site is
     * a LEAD, not a location - check the callers before building on it, including the user's own
     * notes, which is exactly the case this instance covers.
     *
     * ⚠⚠ NOTHING CATCHES A REFUSED RE-LOGIN HERE, AND ADDING ONE WOULD BE INERT. The
     * credentials-present branch below calls makeUser(), which NEVER calls getArlByEmail - it
     * calls callApi("deezer.getUserData"). A re-login is only reached by coming back through
     * callApi's invalid-CSRF branch, where DeezerAuthRejectedException is already converted to
     * ClientException.LoginRequired. A guard here would look correct, compile, and never fire.
     * ⚠⚠ [2026-09-22] THE AUGUST CLOSURE THAT KEPT THIS AMBIGUOUS IS NOW INVALID, AND THAT
     * UNBLOCKS A FIX ELSEWHERE. The closure read: "LoginRequired carries nothing ... RETRY IS
     * ARGUABLY CORRECT FOR THE ARL CASE, so routing the raw form to the login shelf would send ARL
     * failures to a login screen that leads nowhere." That was true while a recoverable stale ARL
     * could surface as LoginRequired. IT NO LONGER CAN.
     * EVERY LoginRequired THE DEEZER EXTENSION CAN THROW, enumerated 2026-09-22 (scope: a recursive
     * grep of deezer-extension/ext/src/main/java - FOUR sites, no others):
     *   DeezerApi, CSRF catch      a silent re-login was REFUSED          -> sign in
     *   DeezerApi, getToken 403    the auth endpoint refused the creds    -> sign in
     *   this file, flag branch     already-latched refusal                -> sign in
     *   this file, isArlExpired    creds ABSENT and the ARL is expired    -> sign in
     *   DeezerApi, gateway auth    NEED_USER_AUTH_REQUIRED, any method    -> sign in  [+2026-10-10]
     *                              EXCEPT deezer.getUserData - see the exclusion note at that throw
     *   DeezerApi, CSRF, ARL-only  renewSessionFromArl got a GUEST answer -> sign in  [+2026-11-01]
     *                              (the ARL itself is dead; the gateway-auth row above now also renews
     *                              first for an ARL-only session, so neither fires on a merely stale sid)
     * FIVE sites as of 2026-10-10. The "FOUR" above is left as the date stamp on the 2026-09-22
     * grep rather than silently re-counted. The fifth passes the test this table exists to apply:
     * reaching a gateway method means handleArlExpiration either let the call through (credentials
     * present and believed live) or was never consulted (none held), so it cannot mean "recoverable
     * without the user" - see DeezerGatewayException.isUserAuthRequired.
     * The silently-recoverable case is the THIRD branch below - `runCatching { api.makeUser() }` -
     * which swallows everything and never throws. So no ambiguous LoginRequired can escape, and a
     * sign-in affordance is now the correct rendering for all five (four until 2026-10-10).
     * ⚠️ IF A SIXTH THROW SITE IS EVER ADDED, CHECK IT AGAINST THIS TABLE FIRST (this read
     * "a FIFTH" until 2026-10-10, when the fifth was added and checked against it). One that can
     * mean "recoverable without the user" would reopen the August problem, and the consumer of that
     * decision is PagedSource.load - see the note there.
     *
     * ⚠️ AND THE RECORDED "LoginRequired CARRIES NOTHING" GAP IS ABOUT THE `else if
     * (isArlExpired)` BRANCH ONLY - the one where credentials are ABSENT, so "user must sign in"
     * and "internal token went stale, no user action possible" genuinely cannot be told apart.
     * It does NOT cover this whole function, and reading it that way is what made the third state
     * (credentials present, used, and REFUSED) look unfixable. That state is distinguishable where
     * it happens; see the note at DeezerApi.callApi's CSRF branch.
     */
    /**
     * ⚠⚠ THE DEAD-SONG CHECK RUNS HERE, OFF THE LIST LOAD (2026-11-02). It used to run inside each list loader
     * (DeezerApi.markUnplayable), so a page, Play, Shuffle and the Android Auto browse all waited for it: 15
     * sequential pipe requests for a ~1,500-song playlist before the first song. Now a loader returns its rows with
     * the verdicts already known (DeezerApi.markKnown) and calls this; the unknown ids are checked in the
     * background and land in DeezerApi's in-memory verdicts, which the next load, the playlist page's marks pass
     * (DeezerPlaylistClient's AVAILABILITY_AWAIT_EXTRA) and the stream path (DeezerTrackClient) read.
     * One job per [key]: a second call while one runs joins it rather than starting another pass.
     * ⚠️ NOTHING ESCAPES extensionScope: the body is runCatching'd, so the Deferred never completes exceptionally
     * and an awaiting [awaitAvailability] never rethrows. A failed or timed-out chunk just leaves its ids unknown,
     * which is the fail-open answer markUnplayable always gave.
     */
    // [2026-11-07] secondAsk: once the check finishes, ask once more for the ids still unknown - the second ask the playlist
    // marks pass makes with markUnplayable. For the liked list, which has no marks pass (DeezerLibraryClient.allRow's note).
    // Inside the same job, so a joining call adds no ask and nothing ever waits on it but awaitAvailability.
    // [CORRECTED 2026-11-07] The liked list now has a marks pass on the phone (DeezerLibraryClient.likedMarksPass), whose
    // markUnplayable asks only for ids still due after this job. secondAsk stays for Android Auto's liked list, which has none.
    // "Unknown" is now "due" (DeezerApi.dueIds): no verdict, or one older than DeezerApi's AVAIL_RECHECK_MS.
    fun checkAvailabilityLater(key: String, tracks: List<Track>, secondAsk: Boolean = false): Boolean {
        if (api.dueIds(tracks).isEmpty()) return false
        val job = availabilityChecks.compute(key) { _, running ->
            running?.takeIf { it.isActive } ?: extensionScope.async {
                runCatching { api.tracksAvailability(api.dueIds(tracks)) }
                if (secondAsk) runCatching { api.tracksAvailability(api.dueIds(tracks)) }
            }
        }!!
        job.invokeOnCompletion { availabilityChecks.remove(key, job) }
        return true
    }

    // Waits for [key]'s running check, if any. Never throws (see checkAvailabilityLater).
    suspend fun awaitAvailability(key: String) {
        availabilityChecks[key]?.await()
    }

    private val availabilityChecks = ConcurrentHashMap<String, Deferred<Unit>>()

    suspend fun handleArlExpiration() {
        val creds = session.credentials
        val isArlExpired = session.arlExpired || creds.arl.isEmpty()
        if (isArlExpired || creds.sid.isEmpty() || creds.token.isEmpty()) {
            if (creds.email.isNotEmpty() && creds.pass.isNotEmpty()) {
                // ⚠⚠ ALREADY REFUSED ONCE - FAIL WITHOUT TOUCHING THE NETWORK. Same outcome as
                // letting makeUser() run (it would reach callApi's invalid-CSRF branch, re-login, be
                // refused, and convert to this exact exception), at none of the cost: no round trip,
                // no rejected credential re-submitted to a shared-account endpoint, and the
                // Injectable mutex is not held across a network call. Cleared on the next successful
                // login - see DeezerSession.credentialsRejected.
                if (session.credentialsRejected) throw ClientException.LoginRequired()
                api.makeUser()
            } else if (isArlExpired) {
                throw ClientException.LoginRequired()
            } else {
                runCatching { api.makeUser() }
            }
        }
    }

    private val shelf: String get() = session.settings?.getString("shelf") ?: DEFAULT_TYPE
    // `!= false` so an UNSET key means ON, matching the SettingSwitch default of true declared in
    // getSettingItems. It read `== true` until 2026-09-24, i.e. unset meant OFF, so the screen
    // showed logging enabled while nothing was ever sent.
    // WHAT IT ENABLES, because "logging" understates it: onMarkAsPlayed -> api.log -> DeezerUtil.log
    // posts the gateway method `log.listen` after 30s of playback, carrying the track id and the
    // page context. It populates the account's Deezer listening history, which is what makes the
    // Deezer Home feed personalised. It is a report to Deezer, not a local log.
    private val log: Boolean get() = session.settings?.getBoolean("log") != false
    private val history: Boolean get() = session.settings?.getBoolean("history") != false

    companion object {
        private const val DEFAULT_TYPE = "grid"
        private const val LIKED_RETRY_MS = 60_000L
    }
}

// [2026-12-05] favorite_song.getList answered without results.data: a failure for hearts (fetchLiked's cooldown), an empty tab for
// Library (loadLikedForLibrary), as each treated it before the two shared one fetch.
// [2026-12-05] [method] added: song.getFavoriteIds (fetchLikedIds) throws it too.
internal class LikedAnswerMissing(method: String) : IllegalStateException("$method answered without results.data")

// [2026-12-05] The account changed while the liked list loaded (fetchLiked's account check). Shown on the Library page as its
// message only: App.kt's report filter skips it (isDeezerAccountChanged), as nothing is wrong and a pull loads the new account.
class DeezerAccountChangedException :
    Exception("Your Deezer account changed while your liked songs were loading. Pull down to refresh.")

/**
 * [2026-11-09] THE LIKED FETCH'S FAILURE AS IT MAY BE REPORTED: each exception's type, plus only an HTTP status or Deezer's error
 * keys, with the original stack. Never the original exception, because Crashlytics records a cause chain unscrubbed and three of
 * the messages that can reach fetchLiked's catch carry account data:
 * - DeezerApi.getToken's "Unexpected code $response": OkHttp's Response.toString includes the URL, whose query holds the email,
 *   the MD5 password and the hash. Reached through callApi's CSRF branch -> silent re-login -> onLogin -> getArlByEmail.
 *   [CORRECTED 2026-12-24] No longer: getToken's message is the status code only. The other two remain.
 * - DeezerApi.requireJsonObject: the first 200 characters of a body that is not a JSON object.
 * - kotlinx-serialization's JsonDecodingException: an excerpt of the JSON input in its message. A truncated getUserData or
 *   user.getArl answer (USER_ID, checkForm, the ARL) decoded inside that re-login would carry it.
 * DeezerGatewayException keeps its method and the error object's keys (REQUEST_ERROR, ...), not their values.
 */
private class LikedFetchFailed(summary: String, cause: Throwable?) : Exception(summary, cause)

private val HTTP_STATUS = Regex("""(?:status |HTTP |code=)(\d{3})""")
private val GATEWAY_ERROR_KEY = Regex("""(?:^|, )([A-Z_]+)=""")

private fun Throwable.scrubbedForReport(): Throwable = LikedFetchFailed(
    generateSequence(this) { it.cause }.take(5).joinToString(" <- ") { it.reportLabel() },
    refusedCause() ?: plainNetworkCause() ?: loginRequiredCause()
).also { it.stackTrace = stackTrace }

/**
 * [2026-11-12] DEEZER REFUSED THE REQUEST WITH AN HTTP 403, as its own Crashlytics issue (the user's decision; e8a9e550, 1178).
 * The report used to group with every other liked-list cause, so muting it would have hidden the rest. The app records a
 * different exception type when it finds this marker in the chain (CapabilityProbeFailure.record), and only then.
 * A 403 here is not an expired session: Deezer's session errors arrive as HTTP 200 with an error object (DeezerAuthRejectedException's
 * note, established June 2026), so it is a refusal in front of the gateway, region, IP or bot, cause unknown. It is therefore
 * neither a re-login nor a plain network failure, and stays reported.
 * ⚠️ THE MESSAGE IS THE CONTRACT, NOT THE TYPE: this class is renamed by the extension's R8, and the app cannot load it. The app
 * matches [LIKED_FETCH_REFUSED_MESSAGE] exactly, the same coupling as DeezerAuthRejectedException's message; change both or neither.
 * A constant with no account data, so it is as safe in a report as the message-less network copies.
 */
private class LikedFetchRefused : Exception(LIKED_FETCH_REFUSED_MESSAGE)

private const val LIKED_FETCH_REFUSED_MESSAGE = "Deezer refused the liked-list request (HTTP 403)"

// callApi's status gate, byte for byte (DeezerApi.callApi, "API call failed with status ${response.code}"), at 403.
private const val CALL_API_STATUS_403 = "API call failed with status 403"

/**
 * [2026-11-12] [LikedFetchRefused] when callApi's status gate answered 403, else null. Null as well when a gateway error or
 * LoginRequired comes first in the chain, the same rule as [plainNetworkCause], so those keep grouping as before.
 * [CORRECTED 2026-11-14] Still null for LoginRequired, but it no longer groups: [loginRequiredCause] marks it and the app does not
 * report it (e8a9e550).
 */
private fun Throwable.refusedCause(): Throwable? {
    for (node in generateSequence(this) { it.cause }.take(5)) {
        if (node is DeezerGatewayException || node is ClientException.LoginRequired) return null
        if (node.message == CALL_API_STATUS_403) return LikedFetchRefused()
    }
    return null
}

/**
 * [2026-11-11] A NEW, MESSAGE-LESS EXCEPTION OF THE SAME TYPE when the failure was the connection, as LikedFetchFailed's cause, so the
 * app's type check (CapabilityProbeFailure.isPlainNetworkFailure) can see it and not report it. Never the original: OkHttp's connect
 * timeout message names the host and the device's local address. Null when a gateway error or LoginRequired comes first in the chain,
 * so those keep reporting as before. The summary still names the original type either way.
 * [CORRECTED 2026-11-14] LoginRequired no longer keeps reporting: [loginRequiredCause] gives it its own message-less copy
 * (Crashlytics e8a9e550). A gateway error first in the chain still reports as before.
 */
internal fun Throwable.plainNetworkCause(): Throwable? =
    generateSequence(this) { it.cause }.take(5).firstNotNullOfOrNull { node ->
        when (node) {
            is DeezerGatewayException, is ClientException.LoginRequired -> return null
            // [2026-12-09] Any failure inside the chosen proxy's tunnel (DeezerProxyTunnelException), ahead of its own cause's type.
            is DeezerProxyTunnelException -> java.io.IOException(PROXY_TUNNEL_FAILED_MESSAGE)
            is java.net.SocketTimeoutException -> java.net.SocketTimeoutException()
            is java.io.InterruptedIOException -> java.io.InterruptedIOException()
            is java.net.ConnectException -> java.net.ConnectException()
            is java.net.NoRouteToHostException -> java.net.NoRouteToHostException()
            is java.net.UnknownHostException -> java.net.UnknownHostException()
            // [2026-11-13] Any other SocketException (a reset, broken pipe or abort, e.g. mid-TLS-handshake: Crashlytics 0a70517c).
            // After ConnectException and NoRouteToHostException, which are SocketExceptions too and keep their own type.
            is java.net.SocketException -> java.net.SocketException()
            is javax.net.ssl.SSLHandshakeException -> javax.net.ssl.SSLHandshakeException("")
            // [2026-12-28] A dropped HTTP/2 connection or a reply that ended early, all as an EOFException, which the app's
            // CapabilityProbeFailure.isDroppedConnection does not report (the user's decision).
            is java.io.EOFException, is okhttp3.internal.http2.StreamResetException,
            is okhttp3.internal.http2.ConnectionShutdownException -> java.io.EOFException()
            // [2026-11-24] A proxy that would not open the tunnel (Crashlytics 8a4f23ba, 1186: a bare IOException thrown by OkHttp
            // ConnectPlan.createTunnel, under a Deezer region proxy). Classed as the connection at the user's decision. Matched on
            // createTunnel's own two messages (okhttp-jvm 5.5.1 ConnectPlan.kt:469 and :477), exact class only, so no other plain
            // IOException is swallowed. The copy carries a constant message the app matches, since a bare IOException type
            // cannot be told apart by type.
            else -> when {
                node.isProxyTunnelFailure() -> java.io.IOException(PROXY_TUNNEL_FAILED_MESSAGE)
                node is java.net.ProtocolException && node.message == "unexpected end of stream" -> java.io.EOFException()
                else -> null
            }
        }
    }

private fun Throwable.isProxyTunnelFailure(): Boolean =
    javaClass == java.io.IOException::class.java && message.orEmpty().let {
        it == "Failed to authenticate with proxy" || it.startsWith("Unexpected response code for CONNECT:")
    }

// [2026-11-24] Byte-identical to CapabilityProbeFailure's PROXY_TUNNEL_FAILED_MESSAGE in :app; the text is the contract, as with
// LIKED_FETCH_REFUSED_MESSAGE. Change both or neither. A constant with no account data.
private const val PROXY_TUNNEL_FAILED_MESSAGE = "The proxy did not open the tunnel"

/**
 * [2026-11-14] A NEW ClientException.LoginRequired as LikedFetchFailed's cause when the failure was a sign-in, so the app's type
 * check (CapabilityProbeFailure.isSignInRequired) can see it and not report it (Crashlytics e8a9e550, 1179: "LikedFetchFailed:
 * LoginRequired"). Before this the chain carried only the label, which no type check can match. Message-less and carries no
 * user id (never the original, which may be ClientException.Unauthorized). Null when a gateway error comes first, the same rule
 * as [plainNetworkCause]; it runs after the other two, so a 403 or a network failure found first still wins.
 * Nothing else reads it: likedFailure reaches only isTrackLoved's throw, and isItemSaved / isItemLiked are called only by
 * Cached.loadMedia's probes, which degrade it to unknown.
 */
private fun Throwable.loginRequiredCause(): Throwable? {
    for (node in generateSequence(this) { it.cause }.take(5)) {
        if (node is DeezerGatewayException) return null
        if (node is ClientException.LoginRequired) return ClientException.LoginRequired()
    }
    return null
}

private fun Throwable.reportLabel(): String = when (this) {
    is DeezerGatewayException ->
        "DeezerGatewayException(method=$method, error=" +
            GATEWAY_ERROR_KEY.findAll(errorText).joinToString("+") { it.groupValues[1] } + ")"
    is ClientException.LoginRequired -> "LoginRequired"
    else -> javaClass.name + (HTTP_STATUS.find(message.orEmpty())?.let { "(HTTP ${it.groupValues[1]})" } ?: "")
}