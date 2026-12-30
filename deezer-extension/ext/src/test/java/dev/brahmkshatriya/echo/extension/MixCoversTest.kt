package dev.brahmkshatriya.echo.extension

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class MixCoversTest {

    private fun url(size: Int, text: Boolean) =
        "https://cdn.test/images/template/daily_v1/$size/${if (text) "text" else "plain"}.jpg?hdnea=st=1~exp=1767200000~hmac=y"

    private fun variant(text: Boolean, vararg sizes: Int) = """{"THEME":"default","TITLE_EMBEDDED":$text,"SIZES":{${
        sizes.joinToString(",") { "\"${it}x$it\":{\"SRCS\":[\"${url(it, text)}\"]}" }
    }}}"""

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    private fun mix(template: String) =
        json("""{"type":"smarttracklist","data":{"SMARTTRACKLIST_ID":"a","TEMPLATE_IMAGE":$template}}""")

    // The text variant first, so taking the first one would fail.
    private val full = """{"TITLE":"a","VARIANTS":[${variant(true, 120, 340, 500, 1200)},${variant(false, 120, 340, 500, 1200)}]}"""

    @Test
    fun takesThePlainCoverNearestTheQuality() {
        fun at(quality: Int) = MixCovers.extras(mix(full), quality)[MixCovers.COVER_EXTRA]
        assertEquals(url(120, false), at(120))
        assertEquals(url(340, false), at(240))
        assertEquals(url(500, false), at(480))
        assertEquals(url(1200, false), at(1800))
        assertEquals("1767200000000", MixCovers.extras(mix(full), 480)[MixCovers.UNTIL_EXTRA])
    }

    @Test
    fun readsTheSmallLetterCopyBesideTheRecord() {
        val item = json("""{"data":{"SMARTTRACKLIST_ID":"a"},"template_image":${full.lowercase()}}""")
        assertEquals(url(500, false), MixCovers.extras(item, 480)[MixCovers.COVER_EXTRA])
    }

    @Test
    fun anythingElseGivesNoCover() {
        val none = emptyMap<String, String>()
        assertEquals(none, MixCovers.extras(json("""{"data":{"SMARTTRACKLIST_ID":"a"}}"""), 480))
        assertEquals(none, MixCovers.extras(mix("null"), 480))
        assertEquals(none, MixCovers.extras(mix("[]"), 480))
        assertEquals(none, MixCovers.extras(mix("""{"VARIANTS":[1,{"TITLE_EMBEDDED":false,"SIZES":{"x":3}}]}"""), 480))
        assertEquals(none, MixCovers.extras(mix("""{"VARIANTS":[${variant(true, 500)}]}"""), 480))
    }
}
