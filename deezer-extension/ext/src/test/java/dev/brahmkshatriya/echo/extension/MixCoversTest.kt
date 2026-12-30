package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Playlist
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MixCoversTest {

    private val signed = "https://cdn.test/images/template/daily_v1/480x480/a.jpg?hdnea=exp=1767200000~acl=x~hmac=y"
    private val plain = "https://cdn.test/images/misc/b/480x480.jpg"

    private fun mix(id: String) = Playlist(id = id, title = id, isEditable = false)
    private fun node(id: String, cover: String, mosaic: String) =
        """{"node":{"id":"$id","cover":{"urls":["$cover"]},"mosaicCover":{"urls":["$mosaic"]}}}"""
    private fun answer(vararg nodes: String): JsonObject =
        Json.parseToJsonElement("""{"data":{"me":{"madeForMe":{"edges":[${nodes.joinToString(",")}]}}}}""").jsonObject

    private fun covers(user: () -> String = { "1" }, request: suspend () -> JsonObject) =
        MixCovers(CoroutineScope(Dispatchers.Unconfined), user, { 0L }, request)

    @Test
    fun takesTheFinishedCoverFromEitherField() {
        val covers = covers { answer(node("a", signed, plain), node("b", plain, signed), node("c", plain, plain)) }
        covers.start()
        assertEquals(signed, covers.on(mix("a")).extras[MixCovers.COVER_EXTRA])
        assertEquals("1767200000000", covers.on(mix("a")).extras[MixCovers.UNTIL_EXTRA])
        assertEquals(signed, covers.on(mix("b")).extras[MixCovers.COVER_EXTRA])
        assertEquals(mix("c"), covers.on(mix("c")))
        assertEquals(mix("d"), covers.on(mix("d")))
    }

    @Test
    fun aLateCoverIsMarkedThenFilled() = runBlocking {
        val sent = CompletableDeferred<JsonObject>()
        val covers = covers { sent.await() }
        covers.start()
        val waiting = covers.on(mix("a"))
        assertEquals("1", waiting.extras[MixCovers.PENDING_EXTRA])
        assertEquals(waiting, covers.fill(waiting))
        sent.complete(answer(node("a", signed, plain)))
        val filled = covers.fill(waiting.copy(extras = waiting.extras + (MixCovers.AWAIT_EXTRA to "1")))
        assertEquals(signed, filled.extras[MixCovers.COVER_EXTRA])
        assertFalse(MixCovers.PENDING_EXTRA in filled.extras)
        assertFalse(MixCovers.AWAIT_EXTRA in filled.extras)
    }

    @Test
    fun aFailureOrAnotherAccountLeavesTheMixAlone() {
        val failing = covers { error("no") }
        failing.start()
        assertEquals(mix("a"), failing.on(mix("a")))
        var user = "1"
        val covers = covers({ user }) { answer(node("a", signed, plain)) }
        covers.start()
        assertTrue(MixCovers.COVER_EXTRA in covers.on(mix("a")).extras)
        user = "2"
        assertEquals(mix("a"), covers.on(mix("a")))
    }
}
