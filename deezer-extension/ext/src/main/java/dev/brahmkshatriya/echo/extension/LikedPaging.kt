package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// [2026-12-05] THE LIKED READS' PURE PARTS, out of DeezerExtension so unit tests can drive them with fake answers
// (LikedPagingTest): paging to the total, the "Not modified" answer, the order, the disk copy and the change set. DeezerExtension
// keeps the locks, the cooldown, the account check (inside its fetch lambdas) and what it does with the results. No network here.

/**
 * Whether a paged read is done after a page of [pageSize] records, [read] read so far, [asked] asked for a page. With a [total], done
 * when it is reached, and an EMPTY page before then is a gap ([gap] is thrown); a short page is not the end, as the gateway may answer
 * fewer than asked. Without a total, done on a short page. Shared by the liked reads and DeezerPlaylistClient.playlistRows.
 */
internal fun pagedListEnds(total: Int?, pageSize: Int, read: Int, asked: Int, gap: (read: Int, total: Int) -> Exception): Boolean {
    if (total == null) return pageSize < asked
    if (read >= total) return true
    if (pageSize == 0) throw gap(read, total)
    return false
}

internal sealed interface LikedPages {
    // The first page was sent the current checksum and answered `{"error":[],"results":"Not modified"}` (37 bytes, PC probe).
    data object NotModified : LikedPages

    // Read in full. [checksum] is the first page's, or null when a later page carried another (the list changed mid-read), so
    // the next read is a full one.
    class Read(val checksum: String?) : LikedPages
}

private const val NOT_MODIFIED = "Not modified"

/**
 * Reads a liked list page by page: [fetch] gets the whole answer for a start and a checksum (sent on the first page only), and
 * [onPage] takes each page's records before the next is asked for. A missing results.data throws LikedAnswerMissing on the first page
 * and IllegalStateException on a later one; a gap before the total throws too (pagedListEnds).
 */
internal suspend fun readLikedPages(
    method: String,
    pageSize: Int,
    sentChecksum: String?,
    fetch: suspend (start: Int, checksum: String?) -> JsonObject,
    onPage: (List<JsonObject>) -> Unit,
): LikedPages {
    var checksum: String? = null
    var start = 0
    while (true) {
        val sent = if (start == 0) sentChecksum else null
        val json = fetch(start, sent)
        // callApi returns the "Not modified" answer normally: it throws only for an error object.
        if (start == 0 && sent != null && (json["results"] as? JsonPrimitive)?.contentOrNull == NOT_MODIFIED)
            return LikedPages.NotModified
        val results = json["results"].objOrNull()
        val page = results?.get("data")?.arrOrNull()?.filterIsInstance<JsonObject>()
        if (results == null || page == null) throw if (start == 0) LikedAnswerMissing(method)
        else IllegalStateException("$method stopped answering at song $start")
        val pageChecksum = (results["checksum"] as? JsonPrimitive)?.contentOrNull
        checksum = if (start == 0) pageChecksum else checksum?.takeIf { it == pageChecksum }
        onPage(page)
        start += page.size
        val total = (results["total"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        if (pagedListEnds(total, page.size, start, pageSize) { read, all ->
                IllegalStateException("$method stopped answering at song $read of $all")
            }) return LikedPages.Read(checksum)
    }
}

private fun JsonObject.sngId(): String? = (this["SNG_ID"] as? JsonPrimitive)?.contentOrNull

/**
 * The hearts' id set (song.getFavoriteIds). [memory] is this session's set and checksum, else [stored] is the disk copy for this
 * account; that one's checksum goes on the first page. [previous] is what a change set compares against (null: nothing to compare).
 * [store] is false only when the disk copy itself was revalidated as "Not modified", which needs no write.
 */
internal class LikedIdsRead(val ids: Set<String>, val checksum: String?, val previous: Set<String>?, val store: Boolean)

internal suspend fun readLikedIds(
    memory: Pair<Set<String>, String?>?,
    stored: LikedStore.Copy?,
    pageSize: Int,
    fetch: suspend (start: Int, checksum: String?) -> JsonObject,
): LikedIdsRead {
    val known = memory ?: stored?.let { it.ids to it.checksum }
    val ids = HashSet<String>()
    return when (val read = readLikedPages("song.getFavoriteIds", pageSize, known?.second, fetch) { page ->
        page.forEach { record -> record.sngId()?.let(ids::add) }
    }) {
        LikedPages.NotModified -> {
            val kept = known!!.first
            LikedIdsRead(kept, known.second, previous = kept, store = stored?.checksum != known.second)
        }
        is LikedPages.Read -> LikedIdsRead(ids, read.checksum, previous = known?.first, store = true)
    }
}

/**
 * The full liked list (favorite_song.getList), each record through [graft] (null or a throw leaves it out), turned round to NEWEST
 * LIKED FIRST: the gateway answers oldest first (PC probe 2026-12-05). [ids] holds every record's SNG_ID, grafted or not.
 */
internal class LikedListRead(val ids: Set<String>, val tracks: List<Track>, val checksum: String?)

internal suspend fun readLikedList(
    pageSize: Int,
    fetch: suspend (start: Int) -> JsonObject,
    graft: (JsonObject) -> Track?,
): LikedListRead {
    val ids = HashSet<String>()
    val grafted = ArrayList<Track>()
    val read = readLikedPages("favorite_song.getList", pageSize, null, { start, _ -> fetch(start) }) { page ->
        page.forEach { record ->
            record.sngId()?.let(ids::add)
            runCatching { graft(record) }.getOrNull()?.let(grafted::add)
        }
    }
    grafted.reverse()
    return LikedListRead(ids, grafted, (read as? LikedPages.Read)?.checksum)
}

/**
 * What changed from [previous] to [now], as (added, removed), for DeezerExtension.onLikedChanged. null when there is nothing to
 * compare ([previous] null: first launch, account switch) or nothing changed, so the hook is not called.
 */
internal fun likedChanges(previous: Set<String>?, now: Set<String>): Pair<Set<String>, Set<String>>? {
    if (previous == null) return null
    val added = now - previous
    val removed = previous - now
    return if (added.isEmpty() && removed.isEmpty()) null else added to removed
}

/**
 * The liked id set on disk: one account's at a time, in the extension's settings (as DeezerApi.AVAIL_STORE_KEY does). Three lines:
 * user id, checksum (blank for none), ids comma-separated. About 11 bytes a song. A copy for another account is never read. Every
 * call is runCatching'd: a settings failure must never fail a heart or reach setLoginUser.
 */
internal class LikedStore(private val settings: () -> Settings?) {
    class Copy(val checksum: String?, val ids: Set<String>)

    fun read(userId: String): Copy? = runCatching {
        if (userId.isBlank()) return null
        val lines = settings()?.getString(KEY)?.split('\n', limit = 3) ?: return null
        if (lines.size != 3 || lines[0] != userId) return null
        Copy(lines[1].ifBlank { null }, lines[2].split(',').filterTo(HashSet()) { it.isNotBlank() })
    }.getOrNull()

    fun write(userId: String, checksum: String?, ids: Set<String>) {
        if (userId.isBlank()) return
        runCatching { settings()?.putString(KEY, "$userId\n${checksum.orEmpty()}\n${ids.joinToString(",")}") }
    }

    fun clear() {
        runCatching { settings()?.putString(KEY, null) }
    }

    companion object {
        const val KEY = "liked_ids_v1"
    }
}
