package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Playlist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * [2026-12-30] The finished covers of the "Made for you" mixes (DeezerParser.toSmartTracklist: Home itself does not send them). One
 * pipe request per Home load, started with it and never waited for:
 * - in time, the mixes go out with their cover ([on]);
 * - late, they go out marked [PENDING_EXTRA], and the app asks for each through loadPlaylist with [AWAIT_EXTRA] ([fill]), which waits
 *   for the same request and sends no other.
 * The mix's own `cover` stays the picture Home gives, and the finished one rides in extras: the app shows that one, and the other when
 * it has none or it does not load. A failure costs only the cover.
 * ⚠ What follows the "?" in these addresses holds the account's user id: never print one.
 */
internal class MixCovers(
    private val scope: CoroutineScope,
    private val userId: () -> String,
    private val now: () -> Long = System::currentTimeMillis,
    private val request: suspend () -> JsonObject,
) {
    private class Cover(val url: String, val field: String)

    /** [others]: for a mix with no finished cover, the kind of picture each field held instead. [problem]: why nothing was read. */
    private class Answer(val covers: Map<String, Cover>, val others: Map<String, String>, val problem: String?)

    // The mix ids are the same for every account ("inspired-by-1"), so an answer counts only for the account it was asked for.
    private class Held(val userId: String) {
        val answer = CompletableDeferred<Answer>()

        @Volatile
        var done: Answer? = null
    }

    @Volatile
    private var held: Held? = null

    fun start() {
        val new = Held(userId())
        held = new
        scope.launch {
            val answer = read()
            new.done = answer
            new.answer.complete(answer)
        }
    }

    private fun held() = held?.takeIf { it.userId == userId() }

    /** A mix as Home sends it, with its finished cover, or marked as still to come. */
    fun on(mix: Playlist): Playlist {
        val held = held() ?: return mix
        val answer = held.done ?: return mix.copy(extras = mix.extras + (PENDING_EXTRA to "1"))
        return mix.with(answer)
    }

    /** The same for a mix sent out before the answer came. Waits for it only when asked to ([AWAIT_EXTRA]). */
    suspend fun fill(mix: Playlist): Playlist {
        val asked = mix.copy(extras = mix.extras - AWAIT_EXTRA)
        if (PENDING_EXTRA !in mix.extras) return asked
        val held = held() ?: return asked
        val answer = held.done
            ?: (if (AWAIT_EXTRA in mix.extras) withTimeoutOrNull(WAIT_MS) { held.answer.await() } else null)
            ?: return asked
        return asked.with(answer)
    }

    private fun Playlist.with(answer: Answer): Playlist {
        val cover = answer.covers[id] ?: return copy(extras = extras - PENDING_EXTRA)
        val until = EXPIRY.find(cover.url)?.groupValues?.get(1)?.toLongOrNull()?.times(1000) ?: (now() + DAY_MS)
        return copy(
            extras = extras - PENDING_EXTRA +
                mapOf(COVER_EXTRA to cover.url, NAME_EXTRA to "1", UNTIL_EXTRA to until.toString())
        )
    }

    private suspend fun read(): Answer {
        val body = try {
            request()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Answer(emptyMap(), emptyMap(), "failed:${e.javaClass.simpleName}")
        }
        val covers = mutableMapOf<String, Cover>()
        val others = mutableMapOf<String, String>()
        val edges = body.child("data").child("me").child("madeForMe").child("edges") as? JsonArray
        edges.orEmpty().forEach { edge ->
            val node = edge.child("node")
            val id = node.child("id").text() ?: return@forEach
            val urls = FIELDS.associateWith { field ->
                when (val sent = node.child(field).child("urls")) {
                    is JsonArray -> sent.mapNotNull { it.text() }
                    else -> listOfNotNull(sent.text())
                }
            }
            val cover = urls.firstNotNullOfOrNull { (field, list) ->
                list.find { it.startsWith("https://") && FINISHED in it.substringBefore('?') }?.let { Cover(it, field) }
            }
            if (cover != null) covers[id] = cover
            else others[id] = urls.entries.joinToString(",") { (field, list) ->
                "$field=" + (list.firstOrNull()?.let { KIND.find(it.substringBefore('?'))?.groupValues?.get(1) ?: "other" } ?: "none")
            }
        }
        val errors = (body.child("errors") as? JsonArray)?.map { it.child("message").text()?.substringBefore('?')?.take(100) }
        return Answer(covers, others, errors?.let { "errors:$it" } ?: if (edges == null) "no-list" else null)
    }

    /**
     * TEMPORARY, asked for by the user: one line per Home load, [mixes] being Home's own ids. Remove once the covers work.
     * - cover= / mosaicCover=: how many mixes took theirs from that field. All of them there: done.
     * - neither=, with why=: "failed:" or "errors:" is the request's own trouble, "missing" a mix Deezer's list does not have, and
     *   "cover=<kind>,mosaicCover=<kind>" that both fields hold another kind of picture, so Deezer does not give the finished one here.
     */
    fun log(mixes: List<String>) {
        val held = held ?: return
        scope.launch {
            val answer = held.answer.await()
            val found = mixes.mapNotNull { answer.covers[it]?.field }.groupingBy { it }.eachCount()
            val without = mixes.filter { it !in answer.covers }
            val why = without.map { answer.others[it] ?: answer.problem ?: "missing" }.distinct()
            println(
                "GladixDeezer MIX-COVER mixes=${mixes.size} " + FIELDS.joinToString(" ") { "$it=${found[it] ?: 0}" } +
                    " neither=${without.size} why=$why"
            )
        }
    }

    private fun JsonElement?.child(key: String) = (this as? JsonObject)?.get(key)
    private fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull

    companion object {
        // Read by the app by literal (FinishedCover, which has the contract). Keep the strings in step.
        const val COVER_EXTRA = "gladix_cover"
        const val NAME_EXTRA = "gladix_cover_name"
        const val UNTIL_EXTRA = "gladix_cover_until"
        const val PENDING_EXTRA = "gladix_cover_pending"
        const val AWAIT_EXTRA = "gladix_cover_await"

        /** pipe's two cover fields for a mix (schema.graphql of music-assistant/deezer-python-gql, type SmartTracklist). */
        private val FIELDS = listOf("cover", "mosaicCover")
        private const val FINISHED = "/images/template/"
        private val KIND = Regex("/images/([a-zA-Z_-]+)/")
        private val EXPIRY = Regex("""\bexp=(\d{9,11})\b""")
        private const val WAIT_MS = 30_000L
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
