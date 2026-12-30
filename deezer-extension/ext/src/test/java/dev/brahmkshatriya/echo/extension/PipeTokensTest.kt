package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.extension.DeezerSession.DeezerCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64

/** [2026-12-28] The sign-in for lyrics and Made for You mixes and its refusal, with the body seen on a TV (1218) and in Crashlytics f57e8013. All account data is made up. */
class PipeTokensTest {

    private val refusal = "\"Invalid Arl provided\""
    private val minute = 60_000L

    private var time = System.currentTimeMillis()
    private val session = DeezerSession().apply {
        updateCredentials(arl = "arl1", sid = "sid1", token = "t", userId = "7", email = "e", pass = "p")
    }
    private val api = DeezerApi(session)
    private val sent = mutableListOf<String>()
    private val waits = mutableListOf<Long>()
    private var renewals = 0
    private var refusing: (DeezerCredentials) -> Boolean = { false }
    private var renew: suspend (DeezerCredentials) -> Boolean = { false }

    // A token as Deezer's: a JWT whose payload has the time it ends, 6 minutes from now.
    private fun granted(): String {
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"exp":${(time + 6 * minute) / 1000},"n":${sent.size}}""".toByteArray())
        return """{"jwt":"h.$payload.s"}"""
    }

    private val tokens = PipeTokens(
        { session.credentials },
        {
            sent += "${it.arl} ${it.sid}"
            api.pipeTokenOf(if (refusing(it)) refusal else granted())
        },
        { renewals++; renew(it) }, { time }, { waits += it; time += it },
    )

    private fun lyrics(byUser: Boolean = false) = runBlocking { tokens.get(patient = true, byUser = byUser) }
    private fun lyricsRefused(byUser: Boolean = false) =
        assertThrows(DeezerPipeArlRefusedException::class.java) { lyrics(byUser) }

    @Test
    fun `the refusal is told apart and its text is only in the details`() {
        val error = assertThrows(DeezerPipeArlRefusedException::class.java) { runBlocking { api.pipeTokenOf(refusal) } }
        assertEquals("Deezer refused this request.", error.message)
        assertTrue(error.toString().contains("Invalid Arl provided"))
        assertFalse("<html>blocked</html>".refusesPipeArl())
        assertFalse("""{"jwt":"Invalid Arl"}""".refusesPipeArl())
    }

    @Test
    fun `a token is kept when the gateway changes the sid`() {
        val first = lyrics()
        session.updateCredentials(sid = "sid2")
        refusing = { true }
        assertEquals(first, lyrics())
        assertEquals(listOf("arl1 sid1"), sent)
    }

    @Test
    fun `a refusal does not break a token that is still valid`() {
        val first = lyrics()
        refusing = { true }
        time += 6 * minute - 10_000
        assertEquals(first, lyrics())
        time += 11_000
        lyricsRefused()
    }

    @Test
    fun `a renewed ARL is asked with, and the token held covers its refusal`() {
        val first = lyrics()
        session.updateCredentials(arl = "arl2", sid = "sid2")
        refusing = { true }
        assertEquals(first, lyrics())
        refusing = { false }
        assertTrue(lyrics() != first)
        assertEquals(listOf("arl1 sid1", "arl2 sid2", "arl2 sid2"), sent)
    }

    @Test
    fun `another account never gets the token held`() {
        lyrics()
        session.updateCredentials(arl = "arl9", userId = "9")
        refusing = { true }
        lyricsRefused()
    }

    @Test
    fun `a short refusal passes, with the credentials of that moment`() {
        refusing = { it.arl == "arl1" && sent.size < 3 }
        lyrics()
        assertEquals(PipeTokens.WAITS_MS, waits)
        sent.clear()
        // The gateway replaced the ARL while lyrics waited.
        time += 10 * minute
        refusing = { credentials -> (credentials.arl == "arl1").also { session.updateCredentials(arl = "arl2", sid = "sid2") } }
        lyrics()
        assertEquals(listOf("arl1 sid1", "arl2 sid2"), sent)
        assertEquals(0, renewals)
    }

    @Test
    fun `a lasting refusal renews the ARL once`() {
        refusing = { it.arl == "arl1" }
        renew = { stale -> session.renewFor(stale) { it.copy(arl = "arl2", sid = "sid2") } }
        lyrics()
        assertEquals(1, renewals)
        assertEquals("arl2 sid2", sent.last())
    }

    @Test
    fun `no second renewal while Deezer goes on refusing`() {
        refusing = { true }
        renew = { stale -> session.renewFor(stale) { it.copy(arl = "arl2") } }
        lyricsRefused()
        time += PipeTokens.COOL_DOWN_MS
        lyricsRefused()
        lyricsRefused(byUser = true)
        assertEquals(1, renewals)
        // Once Deezer has given a token, the next refusal may renew again.
        refusing = { false }
        lyrics()
        time += 10 * minute
        refusing = { true }
        lyricsRefused()
        assertEquals(2, renewals)
    }

    @Test
    fun `the next songs do not wait through the retries, Refresh does a full round`() {
        refusing = { true }
        lyricsRefused()
        assertEquals(3, sent.size)
        waits.clear()
        repeat(2) { lyricsRefused() }
        assertEquals(5, sent.size)
        assertEquals(emptyList<Long>(), waits)
        lyricsRefused(byUser = true)
        assertEquals(PipeTokens.WAITS_MS, waits)
        time += PipeTokens.COOL_DOWN_MS
        lyricsRefused()
        assertEquals(List(2) { PipeTokens.WAITS_MS }.flatten(), waits)
        // A new ARL is worth a full round at once.
        session.updateCredentials(arl = "arl3")
        lyricsRefused()
        assertEquals(List(3) { PipeTokens.WAITS_MS }.flatten(), waits)
    }

    @Test
    fun `the first song that works ends it`() {
        refusing = { true }
        lyricsRefused()
        refusing = { false }
        lyrics()
        assertEquals(4, sent.size)
    }

    @Test
    fun `nothing here is a rejected login or a sign-out`() {
        refusing = { true }
        val before = session.credentials
        lyricsRefused()
        assertEquals(before, session.credentials)
        assertFalse(session.credentialsRejected)
        assertFalse(session.arlExpired)
    }

    @Test
    fun `a renewal that fails or is cut short may run again`() {
        refusing = { true }
        renew = { throw IOException("no network") }
        lyricsRefused()
        lyricsRefused(byUser = true)
        assertEquals(2, renewals)
        renew = { throw CancellationException("next song") }
        assertThrows(CancellationException::class.java) { lyrics(byUser = true) }
        renew = { false }
        lyricsRefused(byUser = true)
        assertEquals(4, renewals)
    }

    @Test
    fun `the callers that fall back do not wait`() {
        refusing = { true }
        assertThrows(DeezerPipeArlRefusedException::class.java) { runBlocking { tokens.get() } }
        assertEquals(1, sent.size)
        assertEquals(0, renewals)
    }

    // --- lyrics and a mix at the same time: both are [get] with patient ---

    // What a mix opened in the car left for later: run only when a test does.
    private val background = mutableListOf<suspend () -> Unit>()

    // As [tokens], but every request, wait and renewal lets the other caller run.
    private val shared = PipeTokens(
        { session.credentials },
        {
            sent += "${it.arl} ${it.sid}"
            yield()
            api.pipeTokenOf(if (refusing(it)) refusal else granted())
        },
        { renewals++; yield(); renew(it) }, { time }, { waits += it; time += it; yield() }, { background += it },
    )

    @Test
    fun `lyrics and a mix refused together share one round and one renewal`() = runBlocking {
        refusing = { it.arl == "arl1" }
        renew = { stale -> session.renewFor(stale) { it.copy(arl = "arl2", sid = "sid2") } }
        val lyrics = async { shared.get(patient = true) }
        val mix = async { shared.get(patient = true) }
        assertEquals(lyrics.await(), mix.await())
        assertEquals(PipeTokens.WAITS_MS, waits)
        assertEquals(1, renewals)
        // Each asked once by itself, then the round: twice, and once with the renewed ARL.
        assertEquals(List(4) { "arl1 sid1" } + "arl2 sid2", sent)
    }

    @Test
    fun `when the shared round fails both get its refusal, Refresh too`() = runBlocking {
        refusing = { true }
        val lyrics = async { runCatching { shared.get(patient = true) }.exceptionOrNull() }
        val mix = async { runCatching { shared.get(patient = true, byUser = true) }.exceptionOrNull() }
        assertTrue(lyrics.await() is DeezerPipeArlRefusedException)
        assertTrue(mix.await() is DeezerPipeArlRefusedException)
        assertEquals(PipeTokens.WAITS_MS, waits)
        assertEquals(1, renewals)
        // And both are in the same cool-down: one request, no waiting.
        sent.clear()
        assertTrue(runCatching { shared.get(patient = true) }.isFailure)
        assertEquals(1, sent.size)
        assertEquals(PipeTokens.WAITS_MS, waits)
    }

    @Test
    fun `leaving the lyrics does not leave the mix waiting`() = runBlocking {
        refusing = { it.arl == "arl1" }
        renew = { stale -> session.renewFor(stale) { it.copy(arl = "arl2") } }
        val lyrics = launch { shared.get(patient = true) }
        val mix = async { shared.get(patient = true) }
        while (waits.isEmpty()) yield()
        lyrics.cancelAndJoin()
        assertTrue(mix.await().isNotEmpty())
        assertEquals(1, renewals)
    }

    @Test
    fun `search does not wait for a round that is running`() = runBlocking {
        refusing = { true }
        val lyrics = launch { runCatching { shared.get(patient = true) } }
        while (waits.isEmpty()) yield()
        assertTrue(runCatching { shared.get() }.exceptionOrNull() is DeezerPipeArlRefusedException)
        assertTrue(lyrics.isActive)
        assertEquals(0, renewals)
        lyrics.join()
        assertEquals(1, renewals)
    }

    // --- a mix opened in the car: its folder holds the lock every other folder needs ---

    // The folder keeps the loader, as AndroidAutoCallback's tracksMap does, and asks it again when opened again.
    private val carFolder = PagedData.Single { listOf(shared.get(inBackground = true)) }

    @Test
    fun `a refused mix in the car fails at once and the next try works`() = runBlocking {
        refusing = { it.arl == "arl1" }
        renew = { stale -> session.renewFor(stale) { it.copy(arl = "arl2", sid = "sid2") } }
        assertTrue(runCatching { carFolder.loadPage(null) }.exceptionOrNull() is DeezerPipeArlRefusedException)
        // Asked once: nothing waited for, nothing renewed, before the folder had its answer.
        assertEquals(listOf("arl1 sid1"), sent)
        assertEquals(emptyList<Long>(), waits)
        assertEquals(0, renewals)
        background.single().invoke()
        assertEquals(1, renewals)
        assertEquals(1, carFolder.loadPage(null).data.size)
    }

    @Test
    fun `a mix in the car does not wait for a running round or start another`() = runBlocking {
        refusing = { true }
        val lyrics = launch { runCatching { shared.get(patient = true) } }
        while (waits.isEmpty()) yield()
        assertTrue(runCatching { carFolder.loadPage(null) }.isFailure)
        assertTrue(lyrics.isActive)
        assertEquals(0, renewals)
        assertTrue(background.isEmpty())
        lyrics.join()
        // In the cool-down too: asked once, nothing started. And a failed background round throws nothing.
        assertTrue(runCatching { carFolder.loadPage(null) }.isFailure)
        assertTrue(background.isEmpty())
        time += PipeTokens.COOL_DOWN_MS
        assertTrue(runCatching { carFolder.loadPage(null) }.isFailure)
        background.single().invoke()
        assertEquals(1, renewals)
    }

    // --- a renewed ARL reaches the stored user ---

    private val user = Json.parseToJsonElement("""{"USER_ID":7,"BLOG_NAME":"Name","USER_PICTURE":"pic"}""").jsonObject

    @Test
    fun `a renewed ARL is saved even when the step after it fails or is cut short`() {
        val saved = mutableListOf<Map<String, String>>()
        session.onUserRenewed = { assertEquals("7", it.id); assertEquals("Name", it.name); saved += it.extras }
        session.updateCredentials(arl = "arl2")
        val steps = listOf<suspend () -> Boolean>({ true }, { false }, { throw IOException("no network") })
        steps.forEach { step -> assertTrue(runBlocking { api.keepingArl("arl2", user, step) }) }
        val cut = CancellationException("next song")
        assertSame(cut, runCatching { runBlocking { api.keepingArl("arl2", user) { throw cut } } }.exceptionOrNull())
        assertEquals(List(4) { "arl2" }, saved.map { it["arl"] })
        // Everything a restart needs, the stored email and password included.
        assertEquals(listOf("7", "sid1", "t", "e", "p"), listOf("user_id", "sid", "token", "email", "pass").map { saved.last()[it] })
        assertFalse(session.credentialsRejected)
        assertFalse(session.arlExpired)
    }

    @Test
    fun `nothing is saved for a user who signed out or switched meanwhile`() {
        var saves = 0
        session.onUserRenewed = { saves++ }
        session.updateCredentials(arl = "arl2")
        runBlocking {
            api.keepingArl("arl2", user) { session.updateCredentials(arl = "", userId = ""); false }
            session.updateCredentials(arl = "arl9", userId = "9")
            api.keepingArl("arl2", user) { false }
        }
        assertEquals(0, saves)
    }

    @Test
    fun `a token pipe did not take is replaced, never used again`() {
        val first = lyrics()
        val second = runBlocking { tokens.get(patient = true, refused = first) }
        assertTrue(second != first)
        refusing = { true }
        assertThrows(DeezerPipeArlRefusedException::class.java) { runBlocking { tokens.get(refused = second) } }
    }

    @Test
    fun `a renewal that ends after a sign-out or a switch writes nothing`() {
        val stale = session.credentials
        session.updateCredentials(arl = "", sid = "", token = "", userId = "", email = "", pass = "")
        assertFalse(session.renewFor(stale) { it.copy(arl = "arl2") })
        assertEquals("", session.credentials.arl)
        session.updateCredentials(arl = "arl9", userId = "9", email = "other")
        assertFalse(session.renewFor(stale) { it.copy(arl = "arl2") })
        assertEquals("arl9", session.credentials.arl)
    }
}
