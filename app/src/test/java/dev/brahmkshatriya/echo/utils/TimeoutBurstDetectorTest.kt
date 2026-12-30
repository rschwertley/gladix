package dev.brahmkshatriya.echo.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

/** [2026-12-28] Which bursts TimeoutBurstDetector reports and which it only logs. */
class TimeoutBurstDetectorTest {

    // Past COOLDOWN_MS: "never reported" is stored as 0.
    private var now = 10 * TimeoutBurstDetector.COOLDOWN_MS
    private val cooldowns = HashMap<String, Long>()
    private val logged = mutableListOf<String>()

    private fun detector() = TimeoutBurstDetector(
        { now }, { now }, { cooldowns[it] ?: 0L }, { key, at -> cooldowns[key] = at },
        { extensionId, kind, count, network -> logged += "$kind $extensionId $count $network" },
    )

    private val detector = detector()

    private fun TimeoutBurstDetector.timeout(id: String, kind: String, mergeWithinMs: Long = 0L) =
        onTimeout(id, kind, "Unmetered", SocketTimeoutException("timeout"), mergeWithinMs)

    /** Three timeouts, a minute apart; what the third gave. */
    private fun TimeoutBurstDetector.burst(id: String, kind: String): HealthMonitor.TimeoutBurstException? {
        repeat(2) { assertNull(timeout(id, kind)); now += 60_000 }
        return timeout(id, kind)
    }

    @Test
    fun `another person's extension is logged, not reported`() {
        val ids = listOf("discord-rpc", "Youtube_music", "spotify", "jellyfin", "saavn_music")
        for (id in ids) {
            assertNull(id, detector.burst(id, "api"))
            assertNull(id, detector.burst(id, "api_drop"))
        }
        assertEquals(ids.flatMap { listOf("api $it 3 Unmetered", "api_drop $it 3 Unmetered") }, logged)
        assertTrue(cooldowns.isEmpty())
    }

    @Test
    fun `one or two timeouts are neither logged nor reported`() {
        repeat(2) { assertNull(detector.timeout("discord-rpc", "api")) }
        assertTrue(logged.isEmpty())
    }

    @Test
    fun `every later burst is logged too`() {
        repeat(2) { assertNull(detector.burst("discord-rpc", "api")) }
        assertEquals(2, logged.size)
    }

    @Test
    fun `Deezer, Combine and Unified are reported`() {
        for (id in listOf("deezer", "echo_combine", "unified")) {
            assertTrue(id, detector.burst(id, "api") is HealthMonitor.TimeoutBurstApiException)
            val drop = detector.burst(id, "api_drop")
            assertTrue(id, drop is HealthMonitor.TimeoutBurstApiDropException)
            assertEquals("api_drop_$id", drop?.stackTrace?.first()?.methodName)
        }
        assertTrue(logged.isEmpty())
    }

    // [2026-12-30] Crashlytics a846b5a7: calls that never got a connection.
    @Test
    fun `timeouts while connecting are logged, not reported, from any extension`() {
        val ids = listOf("deezer", "echo_combine", "unified", "spotify", TimeoutBurstDetector.NO_EXTENSION)
        for (id in ids) assertNull(id, detector.burst(id, TimeoutBurstDetector.API_CONNECT))
        assertEquals(ids.map { "api_connect $it 3 Unmetered" }, logged)
        assertTrue(cooldowns.isEmpty())
    }

    @Test
    fun `timeouts while connecting do not add up with those on an open connection`() {
        repeat(2) {
            assertNull(detector.timeout("deezer", TimeoutBurstDetector.API_CONNECT))
            assertNull(detector.timeout("deezer", "api"))
        }
        assertTrue(logged.isEmpty())
        assertTrue(detector.timeout("deezer", "api") is HealthMonitor.TimeoutBurstApiException)
    }

    // [2026-12-30] Reported as "api" from 2026-12-22 until then.
    @Test
    fun `refused calls are logged, not reported, from any extension`() {
        val ids = listOf("deezer", "echo_combine", "unified", "opengonic")
        for (id in ids) assertNull(id, detector.burst(id, TimeoutBurstDetector.API_REFUSED))
        assertEquals(ids.map { "api_refused $it 3 Unmetered" }, logged)
        assertTrue(cooldowns.isEmpty())
    }

    @Test
    fun `refused calls close together count as one`() {
        fun refuse() = detector.timeout("deezer", TimeoutBurstDetector.API_REFUSED, TimeoutBurstDetector.DROP_MERGE_MS)
        repeat(5) { assertNull(refuse()); now += 100 }
        assertTrue(logged.isEmpty())
        repeat(2) { now += 10_000; assertNull(refuse()) }
        assertEquals(listOf("api_refused deezer 3 Unmetered"), logged)
    }

    @Test
    fun `refused calls do not add to an api burst`() {
        repeat(2) {
            assertNull(detector.timeout("deezer", "api"))
            assertNull(detector.timeout("deezer", TimeoutBurstDetector.API_REFUSED))
        }
        assertTrue(logged.isEmpty())
        assertTrue(detector.timeout("deezer", "api") is HealthMonitor.TimeoutBurstApiException)
    }

    private fun timeoutAt(vararg frames: Pair<String, String>) = SocketTimeoutException("timeout").apply {
        stackTrace = frames.map { (name, method) -> StackTraceElement(name, method, null, -1) }.toTypedArray()
    }

    private val connection = "okhttp3.internal.connection"

    @Test
    fun `DNS, TCP and TLS timeouts are found while connecting, however deep`() {
        val tls = timeoutAt(
            "com.android.org.conscrypt.NativeCrypto" to "SSL_do_handshake",
            "$connection.ConnectPlan" to "connectTls", "$connection.FastFallbackExchangeFinder" to "find",
        )
        val tcp = timeoutAt("java.net.Socket" to "connect", "$connection.ConnectPlan" to "connectTcp")
        val dns = timeoutAt("$connection.RouteSelector" to "next", "$connection.SequentialExchangeFinder" to "find")
        for (timeout in listOf(tls, tcp, dns)) {
            assertTrue(timeout.failedWhileConnecting())
            assertTrue(IllegalStateException(RuntimeException(timeout)).failedWhileConnecting())
        }
    }

    @Test
    fun `a timeout on an open connection is not one while connecting`() {
        val read = timeoutAt(
            "okhttp3.internal.http2.Http2Stream\$StreamTimeout" to "newTimeoutException",
            "$connection.Exchange" to "readResponseHeaders", "$connection.ConnectInterceptor" to "intercept",
            "$connection.RealCall" to "execute",
        )
        assertFalse(read.failedWhileConnecting())
        // An earlier attempt that never connected.
        read.addSuppressed(timeoutAt("$connection.ConnectPlan" to "connectTcp"))
        assertFalse(read.failedWhileConnecting())
    }

    // A new OkHttp that renames these would bring the reports back: failedWhileConnecting finds them by name.
    @Test
    fun `OkHttp still has the classes that connect`() {
        val loader = javaClass.classLoader
        for (name in CONNECTING_CLASSES) assertNotNull(Class.forName(name, false, loader))
    }

    @Test
    fun `a stream burst is reported from any extension`() {
        val burst = detector.burst("some_extension", "stream")
        assertTrue(burst is HealthMonitor.TimeoutBurstStreamException)
        assertEquals("some_extension", burst?.extensionId)
        assertEquals("stream_other", burst?.stackTrace?.first()?.methodName)
        assertEquals("stream_spotify", detector.burst("spotify", "stream")?.stackTrace?.first()?.methodName)
        assertTrue(logged.isEmpty())
    }

    @Test
    fun `an error from no extension is reported under its own frame`() {
        val burst = detector.burst(TimeoutBurstDetector.NO_EXTENSION, "api")
        assertEquals("api_app", burst?.stackTrace?.first()?.methodName)
        assertTrue(logged.isEmpty())
    }

    @Test
    fun `a second report waits for the cooldown, after a restart too`() {
        assertNotNull(detector.burst("deezer", "api"))
        assertNull(detector.burst("deezer", "api"))
        assertNull(detector().burst("deezer", "api"))
        now += TimeoutBurstDetector.COOLDOWN_MS
        assertNotNull(detector.burst("deezer", "api"))
    }

    @Test
    fun `timeouts spread past the window are not a burst`() {
        repeat(4) { assertNull(detector.timeout("deezer", "api")); now += 3 * 60_000 }
    }

    @Test
    fun `drops close together count as one`() {
        repeat(5) { assertNull(detector.timeout("deezer", "api_drop", TimeoutBurstDetector.DROP_MERGE_MS)); now += 100 }
        repeat(2) { now += 10_000; detector.timeout("deezer", "api_drop", TimeoutBurstDetector.DROP_MERGE_MS) }
        assertEquals(1, cooldowns.size)
    }
}
