package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [2026-12-05] The liked reads' pure parts (LikedPaging.kt), against a fake gateway: answers shaped as the PC probe recorded them
 * (results.data[] of {SNG_ID}, results.total, results.checksum; "Not modified" as a bare string in results).
 */
class LikedPagingTest {

    // A gateway holding [ids] (oldest first, as Deezer answers) that answers at most [cap] records a page whatever nb asks for.
    private class FakeGateway(private val ids: List<String>, private val cap: Int, private val checksum: String = "c1") {
        val calls = mutableListOf<Pair<Int, String?>>()

        fun answer(start: Int, sentChecksum: String?): JsonObject {
            calls += start to sentChecksum
            if (sentChecksum != null && sentChecksum == checksum)
                return buildJsonObject { putJsonArray("error") {}; put("results", "Not modified") }
            return buildJsonObject {
                putJsonArray("error") {}
                putJsonObject("results") {
                    putJsonArray("data") { ids.drop(start).take(cap).forEach { id -> addJsonObject { put("SNG_ID", id) } } }
                    put("total", ids.size)
                    put("count", ids.size)
                    put("checksum", checksum)
                }
            }
        }
    }

    private class FakeSettings : Settings {
        val strings = HashMap<String, String?>()
        var writes = 0
        override fun getString(key: String) = strings[key]
        override fun putString(key: String, value: String?) { writes++; strings[key] = value }
        override fun getStringSet(key: String): Set<String>? = null
        override fun putStringSet(key: String, value: Set<String>?) { writes++ }
        override fun getInt(key: String): Int? = null
        override fun putInt(key: String, value: Int?) { writes++ }
        override fun getBoolean(key: String): Boolean? = null
        override fun putBoolean(key: String, value: Boolean?) { writes++ }
    }

    private val ids = (1..23).map { "s$it" }

    // --- paging runs to the known total

    @Test
    fun shortPagesDoNotTruncateWhenTotalIsKnown() = runBlocking {
        // Asks 10 a page; the gateway answers 4. Without the total, the first short page would end the read at 4 songs.
        val gw = FakeGateway(ids, cap = 4)
        val read = readLikedIds(null, null, pageSize = 10) { start, c -> gw.answer(start, c) }
        assertEquals(ids.toSet(), read.ids)
        assertEquals(listOf(0, 4, 8, 12, 16, 20), gw.calls.map { it.first })
    }

    @Test
    fun fullPagesStopAtTheTotalWithoutAnExtraRequest() = runBlocking {
        // Full pages (the gateway answers the 10 asked): 10 + 10 + 3, and the read stops at the total, not on a fourth, empty page.
        val gw = FakeGateway(ids, cap = 10)
        readLikedIds(null, null, pageSize = 10) { start, c -> gw.answer(start, c) }
        assertEquals(listOf(0, 10, 20), gw.calls.map { it.first })
    }

    @Test
    fun pagedListEndsRules() {
        val gap = { r: Int, t: Int -> IllegalStateException("gap $r/$t") }
        assertFalse(pagedListEnds(total = 23, pageSize = 4, read = 4, asked = 10, gap = gap)) // short page, total not reached
        assertTrue(pagedListEnds(total = 23, pageSize = 3, read = 23, asked = 10, gap = gap))
        assertTrue(pagedListEnds(total = null, pageSize = 4, read = 4, asked = 10, gap = gap)) // no total: short page ends
        assertFalse(pagedListEnds(total = null, pageSize = 10, read = 10, asked = 10, gap = gap))
        try {
            pagedListEnds(total = 23, pageSize = 0, read = 8, asked = 10, gap = gap)
            fail("an empty page before the total is a gap")
        } catch (e: IllegalStateException) {
            assertEquals("gap 8/23", e.message)
        }
    }

    @Test
    fun anEmptyPageBeforeTheTotalFailsTheRead() = runBlocking {
        // total says 23 but the gateway stops after 8: thrown, never returned as an 8-song set.
        val gw = FakeGateway(ids.take(8), cap = 4)
        val lying = { start: Int, c: String? ->
            val a = gw.answer(start, c)
            val r = a["results"] as JsonObject
            JsonObject(a + ("results" to JsonObject(r + ("total" to kotlinx.serialization.json.JsonPrimitive(23)))))
        }
        try {
            readLikedIds(null, null, pageSize = 10) { start, c -> lying(start, c) }
            fail("expected a gap error")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("stopped answering at song 8 of 23"))
        }
    }

    // --- fetchLiked's order: newest first

    @Test
    fun likedListComesBackNewestFirst() = runBlocking {
        val gw = FakeGateway(ids, cap = 4)
        val read = readLikedList(pageSize = 10, fetch = { start -> gw.answer(start, null) }) { record ->
            Track(id = (record["SNG_ID"] as kotlinx.serialization.json.JsonPrimitive).content, title = "t")
        }
        assertEquals(ids.reversed(), read.tracks.map { it.id })
        assertEquals(ids.toSet(), read.ids)
        assertEquals("c1", read.checksum)
    }

    @Test
    fun aRecordThatFailsToGraftIsLeftOutButKeepsItsId() = runBlocking {
        val gw = FakeGateway(ids.take(3), cap = 10)
        val read = readLikedList(pageSize = 10, fetch = { start -> gw.answer(start, null) }) { record ->
            val id = (record["SNG_ID"] as kotlinx.serialization.json.JsonPrimitive).content
            if (id == "s2") throw IllegalStateException("bad record") else Track(id = id, title = "t")
        }
        assertEquals(listOf("s3", "s1"), read.tracks.map { it.id })
        assertEquals(setOf("s1", "s2", "s3"), read.ids)
    }

    // --- "Not modified" keeps the saved set and writes nothing

    @Test
    fun notModifiedKeepsTheSavedSetAndWritesNothing() = runBlocking {
        val settings = FakeSettings()
        val store = LikedStore { settings }
        store.write("u1", "c1", setOf("s1", "s2"))
        val writesBefore = settings.writes
        val gw = FakeGateway(ids, cap = 10, checksum = "c1")

        val read = readLikedIds(null, store.read("u1"), pageSize = 10) { start, c -> gw.answer(start, c) }

        assertEquals(listOf(0 to "c1"), gw.calls) // one request, carrying the saved checksum
        assertEquals(setOf("s1", "s2"), read.ids)
        assertEquals("c1", read.checksum)
        assertFalse("the disk copy was what was revalidated: no write", read.store)
        assertNull("nothing changed", likedChanges(read.previous, read.ids))
        assertEquals(writesBefore, settings.writes)
    }

    @Test
    fun aStaleChecksumReadsInFullAndIsStored() = runBlocking {
        val settings = FakeSettings()
        val store = LikedStore { settings }
        store.write("u1", "old", setOf("s1", "s99"))
        val gw = FakeGateway(ids.take(3), cap = 10, checksum = "c2")

        val read = readLikedIds(null, store.read("u1"), pageSize = 10) { start, c -> gw.answer(start, c) }

        assertEquals(setOf("s1", "s2", "s3"), read.ids)
        assertEquals("c2", read.checksum)
        assertTrue(read.store)
        assertEquals(setOf("s1", "s99"), read.previous)
    }

    @Test
    fun storeIsPerAccountAndClears() {
        val settings = FakeSettings()
        val store = LikedStore { settings }
        store.write("u1", null, setOf("a", "b"))
        assertNull("another account's copy is never read", store.read("u2"))
        val copy = store.read("u1")!!
        assertEquals(setOf("a", "b"), copy.ids)
        assertNull(copy.checksum)
        store.clear()
        assertNull(store.read("u1"))
    }

    // --- onLikedChanged's change set

    @Test
    fun changesAreAddedAndRemovedIds() {
        val (added, removed) = likedChanges(setOf("a", "b", "c"), setOf("b", "c", "d", "e"))!!
        assertEquals(setOf("d", "e"), added)
        assertEquals(setOf("a"), removed)
    }

    @Test
    fun noChangeSetWithNothingToCompareOrNothingChanged() {
        assertNull("first launch / account switch: nothing to compare", likedChanges(null, setOf("a")))
        assertNull(likedChanges(setOf("a"), setOf("a")))
    }

    @Test
    fun firstLaunchHasNothingToCompare() = runBlocking {
        // No session set and no disk copy: a full read whose previous is null, so onLikedChanged is not called.
        val gw = FakeGateway(ids, cap = 10)
        val read = readLikedIds(null, null, pageSize = 10) { start, c -> gw.answer(start, c) }
        assertEquals(null to null, gw.calls.first().second to read.previous)
        assertNull(likedChanges(read.previous, read.ids))
        assertTrue(read.store)
    }
}
