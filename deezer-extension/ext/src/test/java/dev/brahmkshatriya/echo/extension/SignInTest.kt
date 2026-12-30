package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.models.NetworkRequest
import dev.brahmkshatriya.echo.common.models.User
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.lang.Thread.sleep
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [2026-12-29] Every way to sign in to Deezer, and the silent sign-in that replaces an expired session (DeezerApi.sharedSignIn). No network:
 * [Server] answers the requests. All logins are made up. After each test nobody may be locked out: a right login must work.
 */
class SignInTest {

    /**
     * Deezer as measured signed out on 2026-12-29: a token (checkForm) belongs to one session and a wrong one is "Invalid CSRF token"; a sid
     * Deezer no longer knows is kept and gets a new session, so a new token; a signed-out sid gets no ARL. [newSids]: not measured, a new sid too.
     */
    private class Server : Interceptor {
        class Session(@Volatile var user: String) { val token = "token${ids.incrementAndGet()}" }

        val sessions = ConcurrentHashMap<String, Session>()
        val arls = ConcurrentHashMap<String, String>()
        val signIns = AtomicInteger()
        val userData = AtomicInteger()
        @Volatile var password = "right"
        @Volatile var account = "7"
        @Volatile var newSids = false
        @Volatile var noUserId = false
        @Volatile var failing: ((String) -> Boolean) = { false }
        @Volatile var before: (String) -> Unit = {}

        fun signedIn(user: String = "7") = "sid${ids.incrementAndGet()}".also { sessions[it] = Session(user) }
        fun arl(user: String = "7") = "arl${ids.incrementAndGet()}".also { arls[it] = user }
        fun knows(c: DeezerSession.DeezerCredentials, user: String = "7") =
            sessions[c.sid]?.let { it.user == user && it.token == c.token } == true && arls[c.arl] == user

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val method = when (request.url.host) {
                "connect.deezer.com" -> "signIn"
                "auth.deezer.com" -> "lyricsToken"
                "pipe.deezer.com" -> "lyrics"
                else -> request.url.queryParameter("method").orEmpty()
            }
            val cookies = request.header("Cookie").orEmpty().split("; ").associate { it.substringBefore("=") to it.substringAfter("=", "") }
            val token = request.url.queryParameter("api_token")
            Thread.sleep(15)
            before(method)
            if (failing(method)) throw IOException("no network")
            var sid = cookies["sid"].orEmpty()
            val body = when (method) {
                "signIn" -> {
                    signIns.incrementAndGet()
                    val right = md5(password) == request.url.queryParameter("password")
                    if (right) { sessions.getOrPut(sid) { Session("0") }.user = account; """{"access_token":"access"}""" }
                    else """{"error":"authenticate user failed"}"""
                }
                "lyricsToken" -> if (arls[cookies["arl"]] in listOf(null, "0")) "\"Invalid Arl provided\"" else {
                    val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":${System.currentTimeMillis() / 1000 + 360}}""".toByteArray())
                    """{"jwt":"h.$payload.s"}"""
                }
                "lyrics" -> """{"data":{"track":{"id":"1"}}}"""
                "user.getArl" -> when {
                    token == "null" -> { sid = signedIn("0"); """{"error":[],"results":""}""" }
                    sessions[sid]?.user.let { it != null && it != "0" } -> """{"error":[],"results":"${arl(sessions[sid]!!.user)}"}"""
                    else -> """{"error":{"NEED_USER_AUTH_REQUIRED":"Require user auth"},"results":{}}"""
                }
                "deezer.getUserData" -> {
                    userData.incrementAndGet()
                    if (newSids) sid = signedIn(sessions[sid]?.user ?: "0")
                    val session = sessions.getOrPut(sid) { Session("0") }
                    arls[cookies["arl"]]?.let { session.user = it }
                    """{"error":[],"results":{"checkForm":"${session.token}","USER":{${if (noUserId) "" else "\"USER_ID\":${session.user},"}"BLOG_NAME":"n","USER_PICTURE":"","LOVEDTRACKS_ID":"5","OPTIONS":{"license_token":"lic"}}}}"""
                }
                else -> {
                    val session = sessions[sid]
                    if (session == null || session.token != token) """{"error":{"VALID_TOKEN_REQUIRED":"Invalid CSRF token"},"results":{}}"""
                    else if (session.user == "0") """{"error":{"NEED_USER_AUTH_REQUIRED":"Require user auth"},"results":{}}"""
                    else """{"error":[],"results":{"ok":1}}"""
                }
            }
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .apply { if (sid.isNotEmpty()) header("Set-Cookie", "sid=$sid; path=/") }
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }

        companion object {
            private val ids = AtomicInteger()
            fun md5(text: String) = java.security.MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }

    private val server = Server()
    private val session = DeezerSession.getInstance()
    private val saved = mutableListOf<User>()
    private lateinit var extension: DeezerExtension
    private lateinit var api: DeezerApi

    // A new process: nothing in memory, whatever is stored outside stays.
    private fun restart() {
        session.updateCredentials("", "", "", "", "", "", "")
        session.setCredentialsRejected(false)
        session.isArlExpired(false)
        session.loginSource = ""
        extension = DeezerExtension()
        api = DeezerApi(session)
    }

    @Before
    fun start() {
        DeezerApi.testServer = server
        restart()
        session.onUserRenewed = { synchronized(saved) { saved += it } }
    }

    @After
    fun stop() {
        restart()
        session.onUserRenewed = null
        DeezerApi.testServer = null
        DeezerApi.signInMs = 20_000L
    }

    private fun user(vararg extras: Pair<String, String>) = User("7", "n", null, null, mapOf("user_id" to "7", "license_token" to "lic") + extras)

    // A login as stored, whose session Deezer still knows.
    private fun stored(password: Boolean = true, web: Boolean = false): User {
        val sid = server.signedIn()
        return user(
            "arl" to server.arl(), "sid" to sid, "token" to server.sessions[sid]!!.token, "email" to if (password) "e" else "",
            "pass" to if (password) "right" else "", *(if (web) arrayOf(DeezerSession.LOGIN_SOURCE_KEY to DeezerSession.LOGIN_SOURCE_WEB) else emptyArray()),
        )
    }

    private fun User.expired() = also { server.sessions.remove(extras["sid"]) }

    // What a song asks for: several requests at once.
    private fun requests(count: Int = 8) = runBlocking(Dispatchers.IO) {
        (1..count).map { async { runCatching { api.callApi("song.$it") } } }.awaitAll()
    }

    private fun assertWorks(signIns: Int, user: String = "7") {
        requests().forEach { it.getOrThrow() }
        assertEquals(signIns, server.signIns.get())
        assertTrue(server.knows(session.credentials, user))
        assertFalse(session.credentialsRejected)
        assertFalse(session.arlExpired)
    }

    private fun assertNotLockedOut() {
        server.password = "right"
        server.failing = { false }
        server.before = {}
        extension.setLoginUser(runBlocking { extension.onLogin("userPass", mapOf("email" to "e", "pass" to "right")) }.first())
        requests().forEach { it.getOrThrow() }
        assertFalse(session.credentialsRejected)
    }

    // --- cold start with a saved login ---

    @Test
    fun `a cold start with a good saved login signs in nobody`() {
        runBlocking { extension.onExtensionSelected() }
        assertFalse(session.credentialsRejected)
        extension.setLoginUser(stored())
        assertWorks(signIns = 0)
        assertEquals(0, server.userData.get())
    }

    @Test
    fun `a cold start with an expired login signs in once, and the next start not at all`() {
        runBlocking { extension.onExtensionSelected() }
        extension.setLoginUser(stored().expired())
        assertWorks(signIns = 1)
        assertEquals(1, saved.size)
        restart()
        runBlocking { extension.onExtensionSelected() }
        extension.setLoginUser(saved.single())
        assertWorks(signIns = 1)
    }

    @Test
    fun `the login in use is never half replaced`() {
        val login = stored().expired()
        extension.setLoginUser(login)
        val seen = ConcurrentHashMap.newKeySet<List<String>>()
        server.before = { session.credentials.run { seen += listOf(arl, sid, token) } }
        assertWorks(signIns = 1)
        val old = listOf("arl", "sid", "token").map { login.extras.getValue(it) }
        assertEquals(setOf(old, session.credentials.run { listOf(arl, sid, token) }), seen + setOf(old))
    }

    @Test
    fun `skipping the song that started it does not stop the sign-in`() = runBlocking {
        extension.setLoginUser(stored().expired())
        val skipped = launch(Dispatchers.IO) { api.callApi("song") }
        while (server.signIns.get() == 0) delay(2)
        skipped.cancelAndJoin()
        assertWorks(signIns = 1)
    }

    // --- the sign-in screen, and a wrong password ---

    @Test
    fun `the sign-in screen signs in once and keeps itself signed in`() {
        val user = runBlocking { extension.onLogin("userPass", mapOf("email" to "e", "pass" to "right")) }.first()
        extension.setLoginUser(user)
        assertWorks(signIns = 1)
        user.expired()
        assertWorks(signIns = 2)
    }

    @Test
    fun `a wrong password on the sign-in screen is refused, and the right one then works`() {
        server.password = "other"
        assertThrows(DeezerAuthRejectedException::class.java) {
            runBlocking { extension.onLogin("userPass", mapOf("email" to "e", "pass" to "right")) }
        }
        assertEquals(1, server.signIns.get())
        assertFalse(session.credentialsRejected)
        assertNotLockedOut()
    }

    @Test
    fun `a saved password Deezer refuses is asked for once, then the right one works`() {
        server.password = "changed"
        extension.setLoginUser(stored().expired())
        requests().forEach { assertTrue(it.exceptionOrNull() is ClientException.LoginRequired) }
        requests().forEach { assertTrue(it.exceptionOrNull() is ClientException.LoginRequired) }
        assertTrue(server.signIns.get() <= 1)
        assertTrue(session.credentialsRejected)
        // The start-up path swallows it, as ever.
        runBlocking { extension.onExtensionSelected() }
        assertEquals(emptyList<User>(), saved)
        assertNotLockedOut()
    }

    @Test
    fun `a refusal does not touch a login typed meanwhile`() {
        server.password = "new"
        extension.setLoginUser(stored().expired())
        server.before = { if (it == "signIn") session.updateCredentials(email = "e", pass = "new") }
        requests(1)
        assertFalse(session.credentialsRejected)
        assertFalse(session.arlExpired)
    }

    // --- web sign-in ---

    private suspend fun webLogin(password: String, account: String = "7"): User {
        val body = Base64.getEncoder().encodeToString("""{"MAIL":"e","PASSWORD":"$password"}""".toByteArray())
        val cookies = mapOf("Cookie" to "arl=${server.arl(account)}; sid=${server.signedIn(account)}")
        return extension.webViewRequest.onStop(
            listOf(
                NetworkRequest("https://www.deezer.com/ajax/gw-light.php?method=deezer_userAuth", emptyMap(), NetworkRequest.Method.POST, body),
                NetworkRequest("https://www.deezer.com/account/", cookies),
            )
        )!!.first()
    }

    @Test
    fun `a web sign-in works and renews with its password`() {
        val user = runBlocking { webLogin("right") }
        extension.setLoginUser(user)
        assertWorks(signIns = 0)
        user.expired()
        assertWorks(signIns = 1)
        assertEquals(DeezerSession.LOGIN_SOURCE_WEB, saved.single().extras[DeezerSession.LOGIN_SOURCE_KEY])
    }

    @Test
    fun `a web sign-in whose password is refused renews from its ARL and stays signed in`() {
        val user = runBlocking { webLogin("hashed") }
        extension.setLoginUser(user)
        user.expired()
        requests().forEach { it.getOrThrow() }
        assertTrue(server.knows(session.credentials))
        assertFalse(session.credentialsRejected)
        assertEquals(1, server.signIns.get())
    }

    // --- a sign-in that fails puts the login back that was in use ---

    private suspend fun typePassword(password: String = "nope", email: String = "typed") =
        extension.onLogin("userPass", mapOf("email" to email, "pass" to password)).first()

    private suspend fun pasteArl(arl: String = server.arl("9")) = extension.onLogin("manual", mapOf("arl" to arl)).first()

    // Each way to sign in, with the request that fails it and the error the user gets.
    private class Way(val step: String, val refused: Boolean, val signIn: suspend () -> Unit)

    private fun ways() = listOf(
        Way("signIn", refused = true) { typePassword() },
        Way("deezer.getUserData", refused = false) { pasteArl() },
        Way("deezer.getUserData", refused = false) { webLogin("typed", "9") },
    )

    private fun state() = session.run { listOf(credentials, loginSource, credentialsRejected, arlExpired) }

    @Test
    fun `a failed sign-in puts the login back, signed in or not, and shows the same error`() {
        for (login in listOf(stored(), stored(web = true), stored(password = false), null)) for (way in ways()) {
            extension.setLoginUser(login)
            val before = state()
            server.failing = { it == way.step && !way.refused }
            val error = runCatching { runBlocking { way.signIn() } }.exceptionOrNull()
            assertTrue("$error", if (way.refused) error is DeezerAuthRejectedException else error is IOException && error.message == "no network")
            server.failing = { false }
            assertEquals(before, state())
            if (login != null) requests().forEach { it.getOrThrow() }
            assertEquals(before, state())
        }
        assertEquals(4, server.signIns.get())
        assertEquals(emptyList<User>(), saved)
        assertNotLockedOut()
    }

    @Test
    fun `backing out of a sign-in at any step puts the login back`() {
        val typed: suspend () -> Unit = { typePassword("right") }
        val steps = listOf("signIn" to typed, "user.getArl" to typed, "deezer.getUserData" to typed) + ways().drop(1).map { it.step to it.signIn }
        for (login in listOf(stored(), null)) for ((step, signIn) in steps) {
            extension.setLoginUser(login)
            val before = state()
            val reached = CountDownLatch(1)
            // The first user.getArl only fetches a sid: the one after the password is meant.
            val signIns = server.signIns.get()
            server.before = { if (it == step && (step != "user.getArl" || server.signIns.get() > signIns)) { reached.countDown(); sleep(300) } }
            runBlocking {
                val trying = launch(Dispatchers.IO) { signIn() }
                assertTrue(reached.await(5, TimeUnit.SECONDS))
                assertFalse(before == state())
                trying.cancelAndJoin()
            }
            server.before = {}
            assertEquals(before, state())
            if (login != null) requests().forEach { it.getOrThrow() }
        }
        assertNotLockedOut()
    }

    @Test
    fun `a TV link that fails puts the login back`() {
        val login = stored()
        extension.setLoginUser(login)
        val before = state()
        // LoginViewModel.onSmartLoginComplete, with a password and no ARL.
        assertTrue(runCatching { runBlocking { typePassword() } }.isFailure)
        extension.setLoginUser(null)
        extension.setLoginUser(login)
        assertEquals(before, state())
        // With an ARL only.
        server.failing = { it == "deezer.getUserData" }
        assertTrue(runCatching { runBlocking { pasteArl() } }.isFailure)
        server.failing = { false }
        assertEquals(before, state())
        assertWorks(signIns = 1)
    }

    @Test
    fun `a failed sign-in does not undo a switch or a sign-out made meanwhile`() {
        val other = User("8", "n", null, null, stored(web = true).extras + mapOf("user_id" to "8", "email" to "other"))
        for (delivered in listOf(other, null)) for (way in ways()) {
            extension.setLoginUser(delivered)
            val expected = state()
            extension.setLoginUser(stored())
            // During the very first request of the try, so its later steps write over the new login too.
            val first = AtomicInteger()
            server.before = { if (first.getAndIncrement() == 0) extension.setLoginUser(delivered) }
            server.failing = { it == way.step && !way.refused }
            assertTrue(runCatching { runBlocking { way.signIn() } }.isFailure)
            server.before = {}
            server.failing = { false }
            assertEquals(expected, state())
        }
    }

    @Test
    fun `a failed sign-in does not undo a silent sign-in that ends meanwhile`() {
        // The typed email is the same one, or another.
        for (typed in listOf("e", "typed")) {
            val login = stored().expired()
            extension.setLoginUser(login)
            saved.clear()
            val silentWaits = CountDownLatch(1)
            val goOn = CountDownLatch(1)
            val first = AtomicInteger()
            val typedSignIn = server.signIns.get() + 1
            server.before = {
                if (it == "deezer.getUserData" && first.getAndIncrement() == 0) { silentWaits.countDown(); goOn.await(5, TimeUnit.SECONDS) }
                if (it == "signIn" && server.signIns.get() == typedSignIn) { goOn.countDown(); while (saved.isEmpty()) sleep(5) }
            }
            runBlocking {
                val song = async(Dispatchers.IO) { runCatching { api.callApi("song") } }
                assertTrue(silentWaits.await(5, TimeUnit.SECONDS))
                assertTrue(runCatching { typePassword(email = typed) }.exceptionOrNull() is DeezerAuthRejectedException)
                song.await()
            }
            server.before = {}
            assertEquals("e" to "right", session.credentials.run { email to pass })
            assertEquals(saved.single().extras["token"], session.credentials.token)
            val signIns = server.signIns.get()
            assertWorks(signIns)
        }
    }

    @Test
    fun `a silent sign-in with the typed login keeps it, though the try itself then fails`() {
        extension.setLoginUser(stored())
        server.password = "new"
        val first = AtomicInteger()
        // The song signs in with the new password of this account while the try waits for its last answer, which never comes.
        server.before = {
            if (it == "deezer.getUserData" && first.getAndIncrement() == 0) {
                server.sessions.clear()
                requests(1).forEach { song -> song.getOrThrow() }
                throw IOException("no network")
            }
        }
        assertTrue(runCatching { runBlocking { typePassword("new", "e") } }.isFailure)
        server.before = {}
        assertEquals("e" to "new", session.credentials.run { email to pass })
        assertWorks(signIns = 2)
    }

    @Test
    fun `songs that play during a failed sign-in do not mark the saved login as refused`() {
        for ((login, way) in listOf(stored() to ways()[0], stored(password = false) to Way("deezer.getUserData", false) { pasteArl("dead") })) {
            extension.setLoginUser(login)
            val before = state()
            val first = AtomicInteger()
            val asked = AtomicInteger()
            server.before = {
                if (it == way.step && first.getAndIncrement() == 0) {
                    requests(3).forEach { song -> if (song.exceptionOrNull() is ClientException.LoginRequired) asked.incrementAndGet() }
                    if (!way.refused) throw IOException("no network")
                }
            }
            assertTrue(runCatching { runBlocking { way.signIn() } }.isFailure)
            server.before = {}
            assertTrue(asked.get() > 0)
            assertEquals(before, state())
            requests().forEach { it.getOrThrow() }
        }
    }

    @Test
    fun `backing out and trying again puts back the first login, not the first try's`() = runBlocking {
        extension.setLoginUser(stored())
        val before = state()
        val reached = CountDownLatch(1)
        val first = AtomicInteger()
        server.before = { if (it == "signIn" && first.getAndIncrement() == 0) { reached.countDown(); sleep(400) } }
        val backedOut = launch(Dispatchers.IO) { runCatching { typePassword() } }
        assertTrue(reached.await(5, TimeUnit.SECONDS))
        server.failing = { it == "deezer.getUserData" }
        assertTrue(runCatching { pasteArl() }.isFailure)
        assertEquals(before, state())
        backedOut.cancelAndJoin()
        assertEquals(before, state())
    }

    @Test
    fun `a good sign-in to another account is not undone`() {
        server.account = "9"
        for (signIn in listOf(suspend { typePassword("right") }, suspend { pasteArl() }, suspend { webLogin("right", "9") })) {
            extension.setLoginUser(stored())
            val user = runBlocking { signIn() }
            assertEquals("9", user.id)
            assertTrue(server.knows(session.credentials, "9"))
            assertEquals(null, session.credentials.before)
            extension.setLoginUser(user)
            assertWorks(server.signIns.get(), "9")
        }
    }

    @Test
    fun `a cold start after a failed sign-in is signed in`() {
        for (way in ways()) {
            val login = stored()
            extension.setLoginUser(login)
            val signIns = server.signIns.get() + if (way.refused) 1 else 0
            server.failing = { it == way.step && !way.refused }
            assertTrue(runCatching { runBlocking { way.signIn() } }.isFailure)
            server.failing = { false }
            assertEquals(emptyList<User>(), saved)
            restart()
            runBlocking { extension.onExtensionSelected() }
            extension.setLoginUser(login)
            assertWorks(signIns)
        }
    }

    // --- a pasted ARL, and a linked TV ---

    @Test
    fun `a pasted ARL works and renews without a sign-in`() {
        val user = runBlocking { extension.onLogin("manual", mapOf("arl" to server.arl())) }.first()
        extension.setLoginUser(user)
        assertWorks(signIns = 0)
        user.expired()
        assertWorks(signIns = 0)
        assertEquals(1, saved.size)
    }

    @Test
    fun `a pasted ARL that died asks to sign in, and a new one works`() {
        val user = runBlocking { extension.onLogin("manual", mapOf("arl" to server.arl())) }.first()
        extension.setLoginUser(user)
        user.expired()
        server.arls.clear()
        requests().forEach { assertTrue(it.exceptionOrNull() is ClientException.LoginRequired) }
        assertFalse(session.credentialsRejected)
        extension.setLoginUser(runBlocking { extension.onLogin("manual", mapOf("arl" to server.arl())) }.first())
        assertWorks(signIns = 0)
    }

    @Test
    fun `a dead ARL is refused, saves nothing and puts the login back, signed in or not`() {
        // Deezer no longer knows it, or its account is a guest.
        for (login in listOf(stored(), stored(web = true), stored(password = false), null)) for (arl in listOf("dead", server.arl("0"))) {
            extension.setLoginUser(login)
            val before = state()
            val error = assertThrows(DeezerDeadArlException::class.java) { runBlocking { pasteArl(arl) } }
            assertEquals("This ARL is invalid or has expired. Enter a different one and try again.", error.message)
            assertEquals(before, state())
            if (login != null) requests().forEach { it.getOrThrow() }
            assertEquals(before, state())
        }
        assertEquals(emptyList<User>(), saved)
        assertEquals(0, server.signIns.get())
        extension.setLoginUser(runBlocking { pasteArl(server.arl()) })
        assertWorks(signIns = 0)
    }

    @Test
    fun `no network or no answer is not a dead ARL`() {
        for (login in listOf(stored(), null)) for (arl in listOf("dead", server.arl())) for (step in listOf("user.getArl", "deezer.getUserData")) {
            extension.setLoginUser(login)
            val before = state()
            for (timeout in listOf(false, true)) {
                server.before = { if (it == step && timeout) throw java.net.SocketTimeoutException("timeout") }
                server.failing = { it == step }
                val error = runCatching { runBlocking { pasteArl(arl) } }.exceptionOrNull()
                assertTrue("$error", error is IOException && error.message == if (timeout) "timeout" else "no network")
                assertEquals(before, state())
            }
            server.before = {}
            server.failing = { false }
        }
    }

    @Test
    fun `an answer without an account is not called a dead ARL`() {
        extension.setLoginUser(stored())
        val before = state()
        server.noUserId = true
        val error = runCatching { runBlocking { pasteArl("dead") } }.exceptionOrNull()
        assertEquals("getUserData failed: no USER_ID — guest or expired session", error?.message)
        assertEquals(before, state())
    }

    @Test
    fun `a cold start with a saved guest account is left as it was`() {
        val sid = server.signedIn("0")
        val token = server.sessions[sid]!!.token
        val guest = User("0", "", null, null, mapOf("user_id" to "0", "arl" to "dead", "sid" to sid, "token" to token, "license_token" to "lic"))
        runBlocking { extension.onExtensionSelected() }
        extension.setLoginUser(guest)
        assertEquals(listOf("0", "dead", sid, token), session.credentials.run { listOf(userId, arl, this.sid, this.token) })
        runBlocking { extension.onExtensionSelected() }
        // Its user is still built, not refused.
        assertEquals("0", runBlocking { api.makeUser() }.first().id)
        assertFalse(session.credentialsRejected)
        assertFalse(session.arlExpired)
        assertEquals(emptyList<User>(), saved)
        assertNotLockedOut()
    }

    @Test
    fun `an empty ARL field, a web and a password sign-in are not checked for a guest`() {
        assertEquals("0", runBlocking { pasteArl("") }.id)
        assertEquals("0", runBlocking { webLogin("right", "0") }.id)
        server.account = "0"
        extension.setLoginUser(null)
        assertFalse(runCatching { runBlocking { typePassword("right") } }.exceptionOrNull() is DeezerDeadArlException)
    }

    @Test
    fun `linking a TV gives it a working login, with the password and without`() {
        extension.setLoginUser(stored())
        val phone = runBlocking { extension.userForPairing(allowRelogin = false) }!!
        assertEquals(0, server.signIns.get())
        assertWorks(signIns = 0)
        // With the password: the TV signs in by itself and renews by itself.
        restart()
        val own = runBlocking { extension.onLogin("userPass", mapOf("email" to "e", "pass" to "right")) }.first()
        extension.setLoginUser(own)
        own.expired()
        assertWorks(signIns = 2)
        // Without: from the phone's ARL alone.
        restart()
        val linked = runBlocking { extension.onLogin("manual", mapOf("arl" to phone.extras.getValue("arl"))) }.first()
        extension.setLoginUser(linked)
        linked.expired()
        assertWorks(signIns = 2)
    }

    @Test
    fun `a TV whose password is refused falls back to the ARL`() {
        val arl = server.arl()
        server.password = "other"
        assertTrue(runCatching { runBlocking { extension.onLogin("userPass", mapOf("email" to "e", "pass" to "right")) } }.isFailure)
        extension.setLoginUser(null)
        extension.setLoginUser(runBlocking { extension.onLogin("manual", mapOf("arl" to arl)) }.first())
        assertWorks(signIns = 1)
    }

    // --- signing out while a sign-in runs ---

    @Test
    fun `signing out during a silent sign-in stays signed out`() {
        listOf(true to "signIn", false to "deezer.getUserData").forEach { (password, step) ->
            extension.setLoginUser(stored(password).expired())
            server.before = { if (it == step) extension.setLoginUser(null) }
            requests()
            session.credentials.run { assertEquals("", arl + sid + token + userId + email + pass) }
            assertEquals(emptyList<User>(), saved)
            assertFalse(session.credentialsRejected)
            assertNotLockedOut()
            extension.setLoginUser(null)
        }
    }

    // --- no network, and no answer ---

    @Test
    fun `no network is not a rejected password, and the next request signs in`() {
        extension.setLoginUser(stored().expired())
        server.failing = { it == "signIn" }
        requests().forEach { assertTrue(it.exceptionOrNull() is IOException) }
        assertFalse(session.credentialsRejected)
        assertFalse(session.arlExpired)
        server.failing = { false }
        assertWorks(signIns = 1)
    }

    @Test
    fun `a sign-in that never answers lets everyone go, and the next request signs in`() {
        extension.setLoginUser(stored().expired())
        DeezerApi.signInMs = 400
        server.before = { if (it == "signIn") Thread.sleep(3_000) }
        val start = System.nanoTime()
        requests().forEach { assertTrue(it.exceptionOrNull() is java.net.SocketTimeoutException) }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_500)
        assertFalse(session.credentialsRejected)
        assertFalse(session.arlExpired)
        server.before = {}
        DeezerApi.signInMs = 20_000
        requests().forEach { it.getOrThrow() }
        assertTrue(server.knows(session.credentials))
    }

    @Test
    fun `an ARL renewal that never answers lets everyone go too`() {
        extension.setLoginUser(stored(password = false).expired())
        DeezerApi.signInMs = 400
        server.before = { if (it == "deezer.getUserData") Thread.sleep(3_000) }
        val start = System.nanoTime()
        requests().forEach { assertTrue(it.exceptionOrNull() is java.net.SocketTimeoutException) }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_500)
        assertFalse(session.arlExpired)
        server.before = {}
        DeezerApi.signInMs = 20_000
        assertWorks(signIns = 0)
    }

    // --- lyrics, which renew the ARL ---

    @Test
    fun `lyrics and songs that need a sign-in at the same time share one`() = runBlocking {
        val login = stored().expired()
        extension.setLoginUser(login)
        server.arls.clear()
        val lyrics = async(Dispatchers.IO) { api.lyrics("1") }
        // The songs start when the lyrics have begun their sign-in.
        while (server.signIns.get() == 0) delay(1)
        assertWorks(signIns = 1)
        lyrics.await()
        assertEquals(1, server.signIns.get())
    }

    // --- deezer.getUserData: a sid and its token go together ---

    @Test
    fun `an account answer keeps the sid and token together`() {
        extension.setLoginUser(stored())
        server.newSids = true
        assertEquals("5", runBlocking { api.lovedTracksId() })
        assertWorks(signIns = 0)
        // An expired session that this very answer renewed needs no sign-in either.
        server.newSids = false
        server.sessions.remove(session.credentials.sid)
        runBlocking { api.lovedTracksId() }
        assertWorks(signIns = 0)
    }

    @Test
    fun `an account answer for a visitor or for an older login is not kept`() {
        extension.setLoginUser(stored().expired())
        server.arls.clear()
        val login = session.credentials
        runBlocking { api.lovedTracksId() }
        assertEquals(login, session.credentials)
        val newer = stored()
        extension.setLoginUser(stored())
        server.newSids = true
        server.before = { if (it == "deezer.getUserData") extension.setLoginUser(newer) }
        runBlocking { api.lovedTracksId() }
        assertEquals(newer.extras["sid"] to newer.extras["token"], session.credentials.run { sid to token })
    }
}
