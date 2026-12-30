package dev.brahmkshatriya.echo.utils

import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.ImportType
import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.extensions.cache.CapabilityProbeFailure
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import dev.brahmkshatriya.echo.playback.exceptions.PlayerException
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

/** [2026-12-28] Which single network failures App's collector and the like/save/follow check leave out of Crashlytics. */
class ExtensionNetworkFailureTest {

    private class OwnTimeoutException : Exception()

    private fun meta(id: String, importType: ImportType) = Metadata(
        className = "Test", path = "test", importType = importType, type = ExtensionType.MUSIC, id = id, name = id,
        version = "1.0", description = "", author = "",
    )

    private fun Throwable.from(id: String, importType: ImportType = ImportType.App) =
        AppException.Other(this, meta(id, importType))

    private val networkFailures = listOf(
        SSLHandshakeException("connection closed"),
        SSLException("Read error: I/O error during system call"),
        SocketException("Broken pipe"),
        IOException("Request timeout has expired [url=https://example.com, request_timeout=10000 ms]"),
        OwnTimeoutException(),
        ProtocolException("unexpected end of stream"),
    )

    private val drops = listOf(
        EOFException(), StreamResetException(ErrorCode.CANCEL), ConnectionShutdownException(),
        ProtocolException("unexpected end of stream"),
    )

    @Test
    fun `a network failure in another person's extension is left out`() {
        for (error in networkFailures) {
            assertEquals("$error", "spotify", error.from("spotify").othersNetworkFailure())
            assertEquals("$error", "spotify", Exception(IOException(error).from("spotify")).othersNetworkFailure())
        }
    }

    @Test
    fun `Deezer, Unified, built-in extensions and our own requests still report`() {
        for (error in networkFailures) {
            assertNull(error.from("deezer", ImportType.BuiltIn).othersNetworkFailure())
            assertNull(error.from("deezer").othersNetworkFailure())
            assertNull(error.from("unified", ImportType.BuiltIn).othersNetworkFailure())
            assertNull(error.from("echo-offline", ImportType.BuiltIn).othersNetworkFailure())
            assertNull(error.othersNetworkFailure())
        }
    }

    @Test
    fun `a real bug in any extension still reports`() {
        val bugs = listOf(
            NullPointerException(), IllegalStateException("boom"), IOException("Unexpected code 500"),
            SocketException("Too many open files"), ProtocolException("Too many follow-up requests: 21"),
        )
        for (bug in bugs) assertNull("$bug", bug.from("spotify").othersNetworkFailure())
    }

    @Test
    fun `playback errors and burst reports still report`() {
        val error = SocketTimeoutException("timeout").from("echo_combine")
        assertNull(PlayerException(null, error).othersNetworkFailure())
        assertNull(
            HealthMonitor.TimeoutBurstApiException("echo_combine", "api", 3, 300, "Unmetered", error).othersNetworkFailure()
        )
    }

    @Test
    fun `the like check leaves out dropped connections`() {
        for (drop in drops) assertTrue("$drop", CapabilityProbeFailure.isDroppedConnection(IOException(drop).from("spotify")))
    }

    @Test
    fun `the like check still reports bugs and sign-in failures`() {
        assertFalse(CapabilityProbeFailure.isDroppedConnection(IllegalStateException("boom").from("spotify")))
        assertFalse(CapabilityProbeFailure.isDroppedConnection(IOException("Unexpected code 500").from("spotify")))
        assertFalse(CapabilityProbeFailure.isDroppedConnection(AppException.LoginRequired(meta("spotify", ImportType.App))))
    }

    // AppUpdater shares this one, so it must not take the drops in.
    @Test
    fun `the updater's check is unchanged`() {
        for (drop in drops) assertFalse("$drop", CapabilityProbeFailure.isPlainNetworkFailure(drop))
    }
}
