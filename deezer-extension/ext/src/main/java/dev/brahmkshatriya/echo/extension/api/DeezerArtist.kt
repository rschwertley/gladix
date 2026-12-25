package dev.brahmkshatriya.echo.extension.api

import dev.brahmkshatriya.echo.extension.DeezerApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class DeezerArtist(private val deezerApi: DeezerApi) {

    private companion object {
        // [2026-12-24] As the public list's pages were. About 1 MB a page for Bach, whose whole list is about 10 MB.
        const val ALBUMS_PAGE = 50
    }

    suspend fun artist(id: String): JsonObject {
        return deezerApi.callApi(
            method = "deezer.pageArtist",
            paramsBuilder = {
                put("art_id", id)
                put ("lang", deezerApi.langCode)
            }
        )
    }

    suspend fun getArtists(userId: String): JsonObject {
        return deezerApi.callApi(
            method = "deezer.pageProfile",
            paramsBuilder = {
                // [2026-11-22] 10000, as liked songs and albums ask (DeezerTrack.getTracks, DeezerAlbum.getAlbums). It was 40
                // from upstream (arrived with 8f4c2f29, no reason recorded), so Library > Artists showed only the first 40
                // followed artists, and DeezerArtistClient.isFollowing, which reads this same list, said "not following" for
                // any artist past them.
                // [CORRECTED 2026-12-05] The 40 cap never existed: Deezer ignores nb (and start) on deezer.pageProfile. Measured
                // 2026-12-05 with a PC probe on the gateway (22 followed artists): nb 0, 5, 7, 52 and 10000, any start, user_id in
                // either case, all returned the whole list, byte for byte. The cap was reasoned from nb=40, never seen on a device
                // (21 followed artists at the 1188 test). nb=10000 is harmless; it does not page and cannot.
                put("nb", 10000)
                put ("tab", "artists")
                put("user_id", userId)
            }
        )
    }

    /**
     * [2026-12-24] ONE PAGE OF AN ARTIST'S ALBUMS, from the logged-in gateway. Was the public api.deezer.com/artist/{id}/albums,
     * which Deezer may close (see the note at DeezerApi.getArlByEmail).
     * filter_role_id [0] leaves out the albums the artist only appears on (role 5). The name and value are those of other
     * open-source clients (d-fi/d-fi-core src/api/api.ts getDiscography; uhwot/orpheusdl-deezer dzapi.py). It is NOT the whole
     * filter: rows with ARTISTS_ALBUMS_IS_OFFICIAL false still come, see DeezerParser.toDiscographyAlbum.
     * [start] counts Deezer's rows, before that second filter. Measured 2026-12-24 with a guest session, in pages of 50: the same
     * albums, order, titles and dates as the public list, no repeats, for Elvis (75), Johnny Cash (167) and Bach (476).
     */
    suspend fun artistAlbums(id: String, start: Int): JsonObject {
        return deezerApi.callApi(
            method = "album.getDiscography",
            paramsBuilder = {
                put("ART_ID", id)
                put("discography_mode", "all")
                putJsonArray("filter_role_id") { add(0) }
                put("nb", ALBUMS_PAGE)
                put("nb_songs", 0)
                put("start", start)
            }
        )
    }

    suspend fun followArtist(id: String) {
        deezerApi.callApi(
            method = "artist.addFavorite",
            paramsBuilder = {
                put("ART_ID", id)
                putJsonObject("CTXT") {
                    put("id", id)
                    put("t", "artist_smartradio")
                }
            }
        )
    }

    suspend fun unfollowArtist(id: String) {
        deezerApi.callApi(
            method = "artist.deleteFavorite",
            paramsBuilder = {
                put("ART_ID", id)
                putJsonObject("CTXT") {
                    put("id", id)
                    put("t", "artist_smartradio")
                }
            }
        )
    }
}