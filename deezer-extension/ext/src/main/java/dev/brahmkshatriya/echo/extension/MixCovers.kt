package dev.brahmkshatriya.echo.extension

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.math.abs

/**
 * [2026-12-30] The finished covers of the "Made for you" mixes, from Home's own reply (page.get): each mix's data.TEMPLATE_IMAGE, and the
 * same as template_image beside it. VARIANTS[] { THEME, TITLE_EMBEDDED, SIZES { "500x500" { SRCS[] } } }, at 120, 340, 500 and 1200. Read
 * in a saved Home reply in R10 (payload.txt, its mobile Home page) and in R11's code (src/service.c, smart_artwork). Neither asks for the
 * field: page.get 2.5 with "smarttracklist" under "horizontal-grid", which DeezerApi.page sends too.
 * The TITLE_EMBEDDED ones say "Daily 1", not the mix's name, so the plain ones are taken and the app writes the name.
 * The mix's own `cover` stays the older picture, and the finished one rides in extras: the app shows the other when a mix has none or it
 * does not load. Nothing here throws: a shape it does not know only means no finished cover.
 * [CORRECTED 2026-12-30] Build 1220 asked pipe for them (madeForMe's cover and mosaicCover), on the belief that Home does not send them.
 * That came from a 2026-09-05 capture, which has no such field. Measured in 1220: both pipe fields hold an artist picture.
 * ⚠ What follows the "?" in these addresses holds the account's user id: never print one.
 */
internal object MixCovers {

    /** The extras for [mix], an item of a Home section, in the size nearest [quality]. Empty when it has no usable cover. */
    fun extras(mix: JsonObject, quality: Int, now: Long = System.currentTimeMillis()): Map<String, String> {
        val url = mix.template()?.either("VARIANTS").arrOrNull().orEmpty()
            .mapNotNull { it.objOrNull() }
            .filter { (it.either("TITLE_EMBEDDED") as? JsonPrimitive)?.booleanOrNull == false }
            .flatMap { it.either("SIZES").objOrNull()?.entries.orEmpty() }
            .mapNotNull { (name, size) ->
                val side = name.substringBefore('x').toIntOrNull() ?: return@mapNotNull null
                val src = size.objOrNull()?.either("SRCS").arrOrNull().orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .find { it.startsWith("https://") && FINISHED in it.substringBefore('?') } ?: return@mapNotNull null
                side to src
            }
            .minByOrNull { (side, _) -> abs(side - quality) }?.second ?: return emptyMap()
        val until = EXPIRY.find(url)?.groupValues?.get(1)?.toLongOrNull()?.times(1000) ?: (now + DAY_MS)
        return mapOf(COVER_EXTRA to url, NAME_EXTRA to "1", UNTIL_EXTRA to until.toString())
    }

    /**
     * TEMPORARY, asked for by the user: one line per Home load. Remove once the covers work. Names only, never a value.
     * - field=: how many of the mixes had TEMPLATE_IMAGE. used=: how many of those gave a cover. Both equal to mixes=: Deezer's side is
     *   done, and a cover that still does not show is the app's fault.
     * - field= below mixes=: Deezer does not send it to this account for this request. lacking= lists what those mixes did have.
     * - used= below field=: it came in a shape [extras] does not read, and template= lists the names inside it.
     */
    fun log(mixes: List<JsonObject>) {
        val lacking = mixes.withIndex().filter { extras(it.value, 0).isEmpty() }
            .groupBy({ (_, mix) ->
                "item=${mix.keys.sorted()} data=${mix.data().keys.sorted()}" +
                    mix.template()?.let { " template=${it.names().sorted()}" }.orEmpty()
            }) { "#${it.index + 1}" }
            .map { (names, which) -> "${which.joinToString(",")} $names" }
        println(
            "GladixDeezer MIX-COVER mixes=${mixes.size} field=${mixes.count { it.template() != null }} " +
                "used=${mixes.size - mixes.count { extras(it, 0).isEmpty() }}" +
                if (lacking.isEmpty()) "" else " lacking=$lacking"
        )
    }

    private fun JsonObject.data() = either("DATA").objOrNull() ?: this
    private fun JsonObject.template() = data()["TEMPLATE_IMAGE"].objOrNull() ?: this["template_image"].objOrNull()

    // The gateway's own record has its names in capitals, the item around it has the same ones in small letters.
    private fun JsonObject.either(name: String): JsonElement? = this[name] ?: this[name.lowercase()]

    private fun JsonElement.names(): Set<String> = objOrNull()?.let { o -> o.keys + o.values.flatMap { it.names() } }
        ?: arrOrNull()?.flatMap { it.names() }?.toSet().orEmpty()

    // Read by the app by literal (FinishedCover, which has the contract). Keep the strings in step.
    const val COVER_EXTRA = "gladix_cover"
    const val NAME_EXTRA = "gladix_cover_name"
    const val UNTIL_EXTRA = "gladix_cover_until"

    private const val FINISHED = "/images/template/"
    private val EXPIRY = Regex("""\bexp=(\d{9,11})\b""")
    private const val DAY_MS = 24L * 60 * 60 * 1000
}
