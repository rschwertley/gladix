package dev.brahmkshatriya.echo.extension.clients

import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extension.DeezerApi
import dev.brahmkshatriya.echo.extension.objOrNull
import dev.brahmkshatriya.echo.extension.arrOrNull
import dev.brahmkshatriya.echo.extension.DeezerGatewayException
import dev.brahmkshatriya.echo.extension.DeezerParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.random.Random

// [2026-12-05] [likedIds]: the liked song ids if loaded, else null (DeezerExtension.likedIdsIfLoaded), for randomTracksFromSongs.
// [CORRECTED 2026-12-06] randomTracksFromSongs is gone; the ids now weight pickSeeds' choice (RadioSeeds.pick).
class DeezerRadioClient(
    private val api: DeezerApi,
    private val parser: DeezerParser,
    private val likedIds: () -> Set<String>? = { null },
) {

    fun loadTracks(radio: Radio): Feed<Track> = PagedData.Single {
        val kind = radio.kind()

        if (kind == RadioKind.PLAYLIST || kind == RadioKind.ALBUM) {
            val sourceId = radio.extras["source_id"]
            // [2026-12-06] Seeds from positions across the whole list (pickSeeds, RadioSeeds). This used to be
            // api.playlist(Playlist(id, ...)).randomTracksFromSongs(parser, 8): that Playlist has no song count, so nb was
            // null and the gateway answered only the first 10 songs - every top-up seeded from those 10 (see RadioSeeds).
            val liked = likedIds().orEmpty()
            val pick = if (sourceId != null) runCatching {
                pickSeeds(radio.extras["source_type"], sourceId, null, liked)
            }.getOrNull()?.takeIf { it.seeds.isNotEmpty() } else null
            val freshSeeds: List<Track>? = pick?.seeds?.map { it.track }

            val seedIds = freshSeeds?.map { it.id }
                ?: radio.extras["seed_ids"]?.split(",")
                ?: listOf(radio.id)
            val seedArtists = freshSeeds?.map { it.artists.firstOrNull()?.id.orEmpty() }
                ?: radio.extras["seed_artists"]?.split(",")
                ?: listOf(radio.extras["artist"].orEmpty())
            val artistId = freshSeeds?.firstOrNull()?.artists?.firstOrNull()?.id.orEmpty()
                .ifBlank { radio.extras["artist"].orEmpty() }

            val includeSeeds = radio.extras["include_seeds"] == "true"
            // [2026-12-06] Seeds first, fewer later: the first page includes every seed song, a top-up (radio(), Track with
            // this station as its context, marks it TOP_UP) about a quarter of them, spread over the list.
            val includedIds = when {
                !includeSeeds -> emptyList()
                radio.extras[TOP_UP] == "true" -> RadioSeeds.spread(seedIds, RadioSeeds.includedOnTopUp(seedIds.size))
                else -> seedIds
            }
            val seedIdSet = seedIds.toSet()
            val (radioResults, fetchedSeedTracks) = coroutineScope {
                val radioJobs = seedIds.zip(seedArtists).map { (tId, aId) ->
                    async {
                        api.radio(tId, aId).resultsArray("data")
                            ?.mapNotNull { it.safeObj()?.toTrack(parser) }
                            ?: emptyList()
                    }
                }
                val seedJobs = if (includedIds.isNotEmpty()) includedIds.map { tId ->
                    async {
                        runCatching {
                            api.track(tId)["results"]?.jsonObject?.toTrack(parser)
                        }.getOrNull()
                    }
                } else emptyList()
                val allRadio = radioJobs.awaitAll().flatten().distinctBy { it.id }
                    .filter { it.id !in seedIdSet }
                val seeds = seedJobs.awaitAll().filterNotNull()
                allRadio to seeds
            }
            val seedsWithCover = fetchedSeedTracks.map { t ->
                if (t.cover == null) t.copy(cover = radio.cover) else t
            }
            // [2026-12-06] Seed songs at RadioSeeds.frontLoad's slots (0, 2, 5, 9, ...), the station's songs shuffled around
            // them. Was (seeds + radio).shuffled(), which put the seeds anywhere and the first song at random.
            val merged = RadioSeeds.frontLoad(seedsWithCover, radioResults.shuffled()).distinctBy { it.id }
            // For PlayerRadio's append line (its seeds= field): seeds/songs in the list:positions;liked=;inc=.
            val stamp = pick?.let { p ->
                "${p.seeds.size}/${p.total}:${p.seeds.joinToString(",") { it.position.toString() }}" +
                    ";liked=${p.seeds.count { it.track.id in liked }};inc=${seedsWithCover.size}"
            } ?: "fallback;inc=${seedsWithCover.size}"

            merged.mapIndexed { index, track ->
                val nextId = merged.getOrNull(index + 1)?.id.orEmpty()
                val stampExtra = if (index == 0) mapOf(SEED_STAMP to stamp) else emptyMap()
                track.copy(extras = track.extras + mapOf("NEXT" to nextId, "artist_id" to artistId) + stampExtra)
            }
        } else {
            // ⚠⚠ "EMPTY TRACKLIST" ARRIVES AS A THROW AND MUST LEAVE AS AN EMPTY LIST. The `?:`
            // fallbacks below cannot help: callApi throws DeezerGatewayException on a non-empty gateway
            // `error`, so resultsArray is never reached. smart.getSmartRadio answers DATA_ERROR
            // "empty tracklist for artist <id>" for artists with no radio, which is the same ANSWER as "no
            // tracks" delivered through the error channel - see DeezerGatewayException.isEmptyTracklist for
            // the measurement (48 events / 8 users on 1116) and why the match is code AND text.
            // ⚠⚠ WHAT THIS UNLOCKS, AND IT IS THE POINT RATHER THAN A SIDE EFFECT: an empty append
            // makes PlayerRadio.isThin true, and isThin opens with `!r.failed` - so while this threw, the
            // Last.fm bridge and the multi-seed escalation were BOTH unreachable. RadioFallback was built
            // and tested against an empty list and had never once seen this error. Returning empty hands
            // the station to it.
            // ⚠️ ACCEPTED, DELIBERATE BEHAVIOUR CHANGE: with failed=false the station counts as SPENT
            // rather than retryable. That is what stops the loop - a thrown load left the station Loaded so
            // every track transition retried it (artist 114420502, dozens of events, correlating with
            // aa_connected=true). Do not "restore" the throw to get retries back; the condition is
            // permanent and retrying it is what produced the report volume.
            // ⚠️ ONLY THIS PREDICATE IS SWALLOWED - everything else rethrows. A real refusal (auth,
            // region, a method that genuinely failed) must still reach the host, or this becomes the
            // silent-failure hole that the gateway-error reporting was added to close.
            val dataArray: JsonArray = try {
                when (kind) {
                    RadioKind.TRACK -> api.mix(radio.id).resultsArray("data") ?: JsonArray(emptyList())
                    RadioKind.ARTIST -> api.mixArtist(radio.id).resultsArray("data") ?: JsonArray(emptyList())
                    RadioKind.FLOW -> api.flow(radio.id).resultsArray("data") ?: JsonArray(emptyList())
                    RadioKind.PLAYLIST, RadioKind.ALBUM -> JsonArray(emptyList())
                }
            } catch (e: DeezerGatewayException) {
                if (!e.isEmptyTracklist) throw e
                JsonArray(emptyList())
            }

            dataArray.mapIndexed { index, song ->
                val track = song.safeObj()?.toTrack(parser) ?: return@mapIndexed null
                val next = dataArray.getOrNull(index + 1)?.safeObj()?.toTrack(parser)
                val nextId = next?.id.orEmpty()

                val addlExtras = when (kind) {
                    RadioKind.TRACK -> mapOf("artist_id" to track.artists.firstOrNull()?.id.orEmpty())
                    RadioKind.ARTIST -> mapOf("artist_id" to radio.id)
                    RadioKind.FLOW -> mapOf("user_id" to "0")
                    RadioKind.PLAYLIST, RadioKind.ALBUM -> emptyMap()
                }

                track.copy(extras = track.extras + mapOf("NEXT" to nextId) + addlExtras)
            }.filterNotNull().let { tracks ->
                // ⚠⚠ THIS STRIP ASSUMES THE CALLER ALREADY QUEUED THE SEED AT INDEX 0. THAT IS
                // HALF OF A CONTRACT AND THE OTHER HALF LIVES IN THE APP - READ BOTH BEFORE CHANGING EITHER.
                // Deezer's api.mix is called with start_with_input_track=false, so the seed is absent or
                // near-duplicated in the results; stripping it here is right ONLY because a track station
                // is supposed to be seed-first, with the tapped track played from index 0 and this mix
                // appended behind it. PlayerCallback.trackRadio is the app side that honours that, and its
                // comment states the same contract from the other direction.
                // ⚠️ PlayerCallback.radio HONOURS NEITHER HALF - it clears the queue and plays the
                // mix directly. Pointed at a Track it produced three defects on 2026-09-10 (wrong first
                // track, total silence, and a dead endless-queue fallback); the fix routes tracks away from
                // it at PlayerViewModel.radio. Anything that sends a Track to PlayerCallback.radio again
                // re-opens all three, and this filter is what makes them silent rather than noisy.
                // ⚠️ THE STRIP CAN REMOVE EVERYTHING. "Underwater" by The Frogmen is served under
                // two album ids, i.e. two track ids, and the title+artist test removes BOTH - a legitimately
                // empty result that is indistinguishable from an exhausted station. The app treats that case
                // at PlayerRadio.play's `thin` predicate; do not "fix" it here by weakening the test, because
                // the two-track loop it prevents is worse than the empty page it produces.
                if (kind == RadioKind.TRACK) {
                    val seedArtist = radio.extras["seed_artist_name"].orEmpty()
                    val seedTitle = radio.extras["seed_title"].orEmpty().stripVersionSuffix()
                    tracks.filter {
                        it.id != radio.id && !(
                            it.artists.firstOrNull()?.name.orEmpty().equals(seedArtist, ignoreCase = true) &&
                            it.title.stripVersionSuffix().equals(seedTitle, ignoreCase = true)
                        )
                    }
                } else tracks
            }
        }
    }.toFeed()

    suspend fun radio(item: EchoMediaItem, context: EchoMediaItem?): Radio = when (item) {
        is Artist -> Radio(
            id = item.id,
            title = item.name + " Radio",
            cover = item.cover,
            extras = mapOf("radio" to "artist")
        )

        // [2026-12-06] One song only, for the station's id and artist: loadTracks picks the real seeds. This used to pick 8
        // that loadTracks then threw away for its own fresh pick (they were used only if that failed, as seed_ids still is).
        is Album -> {
            val seeds = pickSeeds("album", item.id, 1, likedIds().orEmpty()).seeds.map { it.track }
            val seed = seeds.firstOrNull() ?: error("No Radio")
            Radio(
                id = seed.id,
                title = item.title + " Radio",
                cover = item.cover ?: seed.cover,
                extras = mapOf(
                    "radio" to "album",
                    "source_id" to item.id,
                    "source_type" to "album",
                    "artist" to seed.artists.firstOrNull()?.id.orEmpty(),
                    "seed_ids" to seeds.joinToString(",") { it.id },
                    "seed_artists" to seeds.joinToString(",") { it.artists.firstOrNull()?.id.orEmpty() },
                    "include_seeds" to "true"
                )
            )
        }

        is Playlist -> {
            val seeds = pickSeeds("playlist", item.id, 1, likedIds().orEmpty()).seeds.map { it.track }
            val seed = seeds.firstOrNull() ?: error("No Radio")
            Radio(
                id = seed.id,
                title = item.title + " Radio",
                cover = item.cover ?: seed.cover,
                extras = mapOf(
                    "radio" to "playlist",
                    "source_id" to item.id,
                    "source_type" to "playlist",
                    "artist" to seed.artists.firstOrNull()?.id.orEmpty(),
                    "seed_ids" to seeds.joinToString(",") { it.id },
                    "seed_artists" to seeds.joinToString(",") { it.artists.firstOrNull()?.id.orEmpty() },
                    "include_seeds" to "true"
                )
            )
        }

        is Track -> {
            when (context) {
                null -> item.asTrackRadio()
                is Radio -> when (context.kind()) {
                    RadioKind.TRACK -> item.asTrackRadio()
                    RadioKind.ARTIST -> Radio(
                        id = context.id,
                        title = context.title,
                        cover = context.cover,
                        extras = mapOf("radio" to "artist")
                    )
                    // [2026-12-06] TOP_UP: this is a top-up of that station, so loadTracks includes fewer seed songs.
                    RadioKind.PLAYLIST, RadioKind.ALBUM -> context.copy(extras = context.extras + (TOP_UP to "true"))
                    RadioKind.FLOW -> context.copy(title = "${context.title} Flow")
                }
                is Artist -> Radio(
                    id = context.id,
                    title = context.name + " Radio",
                    cover = context.cover,
                    extras = mapOf("radio" to "artist")
                )
                is Playlist -> {
                    val seeds = runCatching {
                        pickSeeds("playlist", context.id, 1, likedIds().orEmpty()).seeds.map { it.track }
                    }.getOrDefault(emptyList())
                    val seed = seeds.firstOrNull()
                    if (seed == null) item.asCollectionTrackRadio("playlist")
                    else Radio(
                        id = seed.id,
                        title = context.title + " Radio",
                        cover = context.cover ?: seed.cover,
                        extras = mapOf(
                            "radio" to "playlist",
                            "source_id" to context.id,
                            "source_type" to "playlist",
                            "artist" to seed.artists.firstOrNull()?.id.orEmpty(),
                            "seed_ids" to seeds.joinToString(",") { it.id },
                            "seed_artists" to seeds.joinToString(",") { it.artists.firstOrNull()?.id.orEmpty() }
                        )
                    )
                }
                is Album -> {
                    val artist = item.artists.firstOrNull()?.takeIf { it.id.isNotBlank() }
                    if (artist != null) Radio(
                        id = artist.id,
                        title = artist.name + " Radio",
                        cover = artist.cover ?: item.cover,
                        extras = mapOf("radio" to "artist")
                    ) else item.asCollectionTrackRadio("album")
                }
                else -> error("No Radio")
            }
        }

        // [2026-12-06] TOP_UP dropped: a station started again from its own Radio (a "Playing from" tap) is a first page.
        is Radio -> if (item.kind() == RadioKind.FLOW && !item.title.endsWith("Flow"))
            item.copy(title = "${item.title} Flow")
        else if (TOP_UP in item.extras) item.copy(extras = item.extras - TOP_UP)
        else item
    }

    private enum class RadioKind { TRACK, ARTIST, PLAYLIST, ALBUM, FLOW }

    private fun Radio.kind(): RadioKind = when (extras["radio"]) {
        "track" -> RadioKind.TRACK
        "artist" -> RadioKind.ARTIST
        "playlist" -> RadioKind.PLAYLIST
        "album" -> RadioKind.ALBUM
        else -> RadioKind.FLOW
    }

    private fun Track.asTrackRadio() = Radio(
        id = id,
        title = title + " Radio",
        cover = cover,
        extras = mapOf(
            "radio" to "track",
            "seed_artist_name" to artists.firstOrNull()?.name.orEmpty(),
            "seed_title" to title
        )
    )

    private fun Track.asCollectionTrackRadio(tag: String) = Radio(
        id = id,
        title = title,
        cover = cover,
        extras = mapOf(
            "radio" to tag,
            "artist" to artists.firstOrNull()?.id.orEmpty()
        )
    )

    // ⚠️ MIRRORED APP-SIDE — EDIT BOTH OR NEITHER. PlayerRadio's companion carries VERSION_SUFFIX with
    // the identical pattern, used by its append dedup (dedupKey's title+artist fallback when a Track has no
    // ISRC). It is a COPY on purpose: the app cannot depend on this extension module, and the app-side rule
    // has to hold for every extension, not just Deezer. The two are therefore free to drift, and drift is
    // the whole risk — if you widen this one (e.g. to strip " - Live at X", which neither currently does),
    // widen the app's too or TRACK stations will filter differently from every other kind.
    // The two filters do NOT overlap fully and both are deliberate: this one compares against the SEED
    // (radio.extras seed_title / seed_artist_name), which the app-side filter cannot see — it only knows
    // what is in the queue — so this still removes a seed that was never queued or has scrolled out of the
    // app's dedup window. Keeping both was decided 2026-09-09, not left by omission.
    // [2026-12-06] The app-side copy moved from PlayerRadio's companion to RadioMatch.VERSION_SUFFIX (PlayerRadio's
    // stripVersionSuffix delegates to it). Same pattern; mirror that one now.
    private val versionSuffixRegex = Regex(
        """\s*\(.*\)\s*$""",
        RegexOption.IGNORE_CASE
    )

    private fun String.stripVersionSuffix() = replace(versionSuffixRegex, "").trim()

    // Lenient (DeezerJson): callers degrade to an empty radio, which PlayerRadio already treats
    // as a transient failure rather than content.
    private fun JsonObject.resultsArray(key: String): JsonArray? =
        this["results"].objOrNull()?.get(key)?.arrOrNull()

    private fun JsonElement.safeObj(): JsonObject? =
        runCatching { this.jsonObject }.getOrNull()

    private fun JsonObject.toTrack(parser: DeezerParser): Track =
        parser.run { this@toTrack.toTrack() }

    /** A chosen seed and its position (0-based) in the playlist or album. */
    private class Seed(val position: Int, val track: Track)

    private class SeedPick(val seeds: List<Seed>, val total: Int)

    /**
     * [2026-12-06] Replaces randomTracksFromSongs. [count] null: RadioSeeds.seedCount for the list's size.
     * PLAYLIST: the song count from the header (api.playlistHeader, nb 0), then one playlist.getSongs page of
     * RadioSeeds.WINDOW songs at each of RadioSeeds.positions, at most 4 at once - never the whole playlist (the Dec 5 ANR,
     * see RadioSeeds). ALBUM: deezer.pageAlbum's song list as before (albums are small), the same positions over it.
     * A page that fails only loses its seed.
     * [liked]: the liked song ids (DeezerExtension.likedIdsIfLoaded), weighted by RadioSeeds.pick. Not loaded: no
     * weight, and no wait for them (a radio start does not pay for the hearts' fetch).
     * [CORRECTED 2026-12-06] The old pick (randomTracksFromSongs, corrected 2026-12-05 to read the liked id set) let liked
     * songs OVERRIDE the pick: with 8 or more liked songs in a playlist, only liked songs were ever seeds. Now a weight.
     */
    private suspend fun pickSeeds(sourceType: String?, sourceId: String, count: Int?, liked: Set<String>): SeedPick {
        val random = Random.Default
        if (sourceType == "playlist") {
            val playlist = Playlist(id = sourceId, title = "", isEditable = false)
            val total = api.playlistHeader(playlist).playlistTotal() ?: return SeedPick(emptyList(), 0)
            val n = count ?: RadioSeeds.seedCount(total)
            val gate = Semaphore(4)
            val seeds = coroutineScope {
                RadioSeeds.positions(total, n, random).map { start ->
                    async {
                        gate.withPermit {
                            runCatching {
                                val rows = api.playlistSongs(playlist, start, RadioSeeds.WINDOW)["results"].objOrNull()
                                    ?.get("data")?.arrOrNull().orEmpty()
                                    .mapIndexedNotNull { i, e -> e.safeObj()?.toTrack(parser)?.let { Seed(start + i, it) } }
                                RadioSeeds.pick(rows, { it.track.id in liked }, random)
                            }.getOrNull()
                        }
                    }
                }.awaitAll()
            }.filterNotNull().distinctBy { it.track.id }
            return SeedPick(seeds, total)
        }
        val songs = api.album(Album(id = sourceId, title = ""))["results"].objOrNull()
            ?.get("SONGS")?.objOrNull()?.get("data")?.arrOrNull().orEmpty()
            .mapNotNull { it.safeObj()?.toTrack(parser) }
        val n = count ?: RadioSeeds.seedCount(songs.size)
        val seeds = RadioSeeds.positions(songs.size, n, random).mapNotNull { start ->
            val window = (start until minOf(start + RadioSeeds.WINDOW, songs.size)).map { Seed(it, songs[it]) }
            RadioSeeds.pick(window, { it.track.id in liked }, random)
        }.distinctBy { it.track.id }
        return SeedPick(seeds, songs.size)
    }

    // The header's song count: SONGS.total, else DATA.NB_SONG (both present with nb 0, measured 2026-12-05, see
    // DeezerPlaylist.playlistHeader). Numbers or numeric strings.
    private fun JsonObject.playlistTotal(): Int? {
        val results = this["results"].objOrNull() ?: return null
        fun JsonElement?.asInt() = (this as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        return results["SONGS"].objOrNull()?.get("total").asInt()
            ?: results["DATA"].objOrNull()?.get("NB_SONG").asInt()
    }

    private companion object {
        // [2026-12-06] Set by radio() on a playlist or album station handed back as a song's context: a top-up page.
        const val TOP_UP = "radio_top_up"
        // [2026-12-06] On a playlist or album page's first song: which seeds it used, for PlayerRadio's append line
        // (RadioShaping.RADIO_SEEDS_EXTRA in the app, the same string - the app cannot depend on this module).
        const val SEED_STAMP = "radio_seeds"
    }
}