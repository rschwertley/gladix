package dev.brahmkshatriya.echo.extension.clients

import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.helpers.Page
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extension.DeezerApi
import dev.brahmkshatriya.echo.extension.objOrNull
import dev.brahmkshatriya.echo.extension.arrOrNull
import dev.brahmkshatriya.echo.extension.requireArr
import dev.brahmkshatriya.echo.extension.requireObj
import dev.brahmkshatriya.echo.extension.DeezerExtension
import dev.brahmkshatriya.echo.extension.DeezerParser
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class DeezerArtistClient(private val deezerExtension: DeezerExtension, private val api: DeezerApi, private val parser: DeezerParser) {

    fun getShelves(artist: Artist): Feed<Shelf> = PagedData.Single {
        deezerExtension.handleArlExpiration()
        val jsonObject = api.artist(artist.id)
        val resultsObject = jsonObject["results"].objOrNull() ?: return@Single emptyList()

        listOfNotNull(likedSongsShelf(artist)) + orderedKeys.flatMap { key ->
            val payload = resultsObject[key] ?: return@flatMap emptyList()
            when (key) {
                "ALBUMS" -> listOfNotNull(buildAlbumsShelf(artist, payload.jsonObject))
                "TOP" -> buildTopTracksShelf(artist, payload.jsonObject)
                "RELATED_ARTISTS" -> listOfNotNull(buildRelatedArtistsShelf(artist, payload.jsonObject))
                else -> listOfNotNull(shelfFactories[key]?.invoke(parser, payload.jsonObject))
            }
        }
    }.toFeed()

    /**
     * ⚠️ "FAVORITE TRACKS" (titled "Liked songs" until 2026-10-31) - ONE ENTRY, FIRST ON THE PAGE (2026-10-30), like Spotify's: the user's liked songs by
     * this artist (DeezerExtension.likedByArtist - by artist id, or credited as a guest after "feat."). null
     * for a guest session or no match, so no entry shows.
     * ONE ENTRY, NOT ROWS: a song tapped ON the artist page has the artist as its context, which
     * FeedClickListener.isOrderedCollection does not treat as a collection, so it would start a radio; and
     * declaring the liked list for the whole artist feed would also catch a liked song in Top. The opened page
     * is its own feed with showPlayAndShuffle + customTrackList, so a tap queues the list from that song and
     * Play/Shuffle queue all of it, in the order shown - the 1147 declared-list path, as Library -> Tracks.
     * REQUESTS: none for the artist page (the liked list is the session's one fetch, usually already made by
     * the first heart check). Opening the page makes NO song fetch - LikedEntry.toTrack rebuilds the grafted
     * Tracks with FALLBACK_ID intact - and one markUnplayable batch, as every list open does (1148).
     */
    private suspend fun likedSongsShelf(artist: Artist): Shelf? {
        val liked = deezerExtension.likedByArtist(artist)
        if (liked.isEmpty()) return null
        return Shelf.Category(
            id = "liked",
            // Same wording as DeezerLibraryClient.FAVORITE_TRACKS (Library's tile) and Deezer's own app.
            title = "Favorite tracks",
            subtitle = if (liked.size == 1) "1 song" else "${liked.size} songs",
            feed = Feed(listOf()) {
                val tracks = api.markUnplayable(liked.map { it.toTrack() })
                tracks.map<Track, Shelf> { it.toShelf() }.toFeedData(
                    Feed.Buttons(showPlayAndShuffle = true, customTrackList = tracks)
                )
            },
        )
    }

    private fun buildTopTracksShelf(artist: Artist, jObject: JsonObject): List<Shelf> {
        val shelf = parser.run {
            jObject["data"]?.jsonArray?.toShelfItemsList("Top") as? Shelf.Lists.Items
        }
        val list = shelf?.list?.filterIsInstance<Track>().orEmpty()
        if (list.isEmpty()) return emptyList()
        return listOf(Shelf.Category("top", "Top", feed = null)) +
            list.take(5).map { Shelf.Item(it) }
    }

    private fun buildRelatedArtistsShelf(artist: Artist, jObject: JsonObject): Shelf? {
        val shelf = parser.run {
            jObject["data"]?.jsonArray?.toShelfItemsList("Related Artists") as? Shelf.Lists.Items
        }
        val list = shelf?.list.orEmpty()
        if (list.isEmpty()) return null
        return Shelf.Lists.Items(
            id = shelf!!.id,
            title = shelf.title,
            subtitle = shelf.subtitle,
            type = Shelf.Lists.Type.Linear,
            // [2026-12-24] Pipe, was the public api.deezer.com/artist/{id}/related. The row itself comes with the artist page
            // (deezer.pageArtist), so a Pipe failure cannot touch the page.
            // [2026-12-24, later] ANY PIPE FAILURE, OR AN EMPTY REPLY, SHOWS THE ROW'S OWN ARTISTS (the user's decision), the rule of
            // DeezerSearchClient.withPipeTracks: Pipe can refuse while the gateway works. Cancellation still cancels, and a sign-in
            // error still asks to sign in (handleArlExpiration throws it, outside the catch).
            more = PagedData.Single<Shelf> {
                deezerExtension.handleArlExpiration()
                val related = try {
                    api.relatedArtists(artist.id).map { node -> parser.run { node.toArtistFromPipe() } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ClientException.LoginRequired) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                related.ifEmpty { list }.map { it.toShelf() }
            }.toFeed(),
            list = list
        )
    }

    // No availability dimming for albums: Deezer's artist lists (REST, gw pageArtist, Pipe) already leave out albums that can't be opened (capture 2026-11-16). Reopen only if a DeezerAlbumUnavailableException report's alb_id is still listed on an artist page.
    // [CORRECTED 2026-12-18] DeezerAlbumUnavailableException is no longer reported to Crashlytics (App's report filter,
    // isDeezerAlbumUnavailable), so no such report will arrive. The reopen trigger is now a user report of a dead album
    // still listed on an artist page.
    private fun buildAlbumsShelf(artist: Artist, jObject: JsonObject): Shelf? {
        val shelf = parser.run {
            jObject["data"]?.jsonArray?.toShelfItemsList("Albums") as? Shelf.Lists.Items
        }
        val list = shelf?.list.orEmpty()
        if (list.isEmpty()) return null
        return Shelf.Lists.Items(
            id = shelf!!.id,
            title = shelf.title,
            subtitle = shelf.subtitle,
            type = Shelf.Lists.Type.Linear,
            more = PagedData.Continuous<Shelf> { continuation ->
                deezerExtension.handleArlExpiration()
                val page = albumsPage(artist, continuation?.toIntOrNull() ?: 0)
                // The row above shows albums, so an empty list here would be wrong: show the row's own.
                if (continuation == null && page.data.isEmpty()) Page(list.map { it.toShelf() }, null) else page
            }.toFeed(),
            list = list
        )
    }

    /**
     * [2026-12-24] The next albums from Deezer's row [from] on. The continuation counts Deezer's rows, not the ones kept, and a
     * page with nothing kept loads the next one at once, so the list never ends early and never returns empty pages in a row
     * (PagedData.Continuous.loadAllInternal stops at 10). Elvis's last 53 rows are all unofficial, for one.
     * A failed call, or a reply without its list, throws: the page shows the error with Refresh. The public list's error replies
     * had no "data" and showed as an empty page.
     */
    private suspend fun albumsPage(artist: Artist, from: Int): Page<Shelf> {
        var albums = emptyList<Shelf>()
        var next: Int? = from
        while (albums.isEmpty() && next != null) {
            val results = api.artistAlbums(artist.id, next)["results"].requireObj("results")
            val rows = results["data"].requireArr("results.data")
            albums = rows.mapNotNull { row ->
                runCatching { parser.run { row.jsonObject.toDiscographyAlbum(artist) }?.toShelf() }.getOrNull()
            }
            val end = next + rows.size
            val total = results["total"]?.jsonPrimitive?.content?.toIntOrNull()
            next = end.takeIf { rows.isNotEmpty() && (total == null || end < total) }
        }
        return Page(albums, next?.toString())
    }

    suspend fun loadArtist(artist: Artist): Artist {
        deezerExtension.handleArlExpiration()
        val jsonObject = api.artist(artist.id)
        val resultsObject = jsonObject["results"].objOrNull() ?: return artist
        return parser.run { resultsObject.toArtist() }
    }

    suspend fun isFollowing(item: EchoMediaItem): Boolean {
        // Lenient at every hop: "not following" is the honest answer when the shape is not what
        // we expect, and it is also what an absent key already produced. See DeezerJson.
        val dataArray = api.getArtists()["results"].objOrNull()
            ?.get("TAB")?.objOrNull()
            ?.get("artists")?.objOrNull()
            ?.get("data")?.arrOrNull() ?: return false

        return dataArray.any { artistItem ->
            val artistId = artistItem.jsonObject["ART_ID"]?.jsonPrimitive?.content
            artistId == item.id
        }
    }

    fun getFollowersCount(item: EchoMediaItem): Long? = item.extras["followers"]?.toLongOrNull()

    private companion object {
        private fun Shelf.isEffectivelyEmpty(): Boolean = when (this) {
            is Shelf.Lists.Items -> list.isEmpty()
            is Shelf.Lists.Tracks -> list.isEmpty()
            else -> false
        }
        private fun Shelf?.nullIfEmpty(): Shelf? = this?.takeIf { !it.isEffectivelyEmpty() }

        private val shelfFactories: Map<String, DeezerParser.(JsonObject) -> Shelf?> = mapOf(
            "HIGHLIGHT" to filterEmpty { jObject ->
                jObject["ITEM"]?.jsonObject?.toShelfItemsList("Highlight")
                    ?.takeIf { it !is Shelf.Lists.Items || it.list.size > 1 }
            },
            "SELECTED_PLAYLIST" to filterEmpty { jObject ->
                jObject["data"]?.jsonArray?.toShelfItemsList("Selected Playlists").nullIfEmpty()
            },
            "RELATED_PLAYLIST" to filterEmpty { jObject ->
                jObject["data"]?.jsonArray?.toShelfItemsList("Related Playlists").nullIfEmpty()
            },
        )

        private fun filterEmpty(
            block: DeezerParser.(JsonObject) -> Shelf?
        ): DeezerParser.(JsonObject) -> Shelf? = { json ->
            block(this, json)?.takeIf { !it.isEffectivelyEmpty() }
        }

        private val orderedKeys = listOf(
            "TOP",
            "HIGHLIGHT",
            "SELECTED_PLAYLIST",
            "ALBUMS",
            "RELATED_PLAYLIST",
            "RELATED_ARTISTS"
        )
    }
}