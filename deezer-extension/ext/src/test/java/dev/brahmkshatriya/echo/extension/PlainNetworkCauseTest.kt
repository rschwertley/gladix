package dev.brahmkshatriya.echo.extension

import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException

/** [2026-12-28] The app does not report an EOFException under the liked fetch (CapabilityProbeFailure.isDroppedConnection). */
class PlainNetworkCauseTest {

    @Test
    fun `dropped connections become a message-less EOFException`() {
        val drops = listOf(
            EOFException("\\n not found"), StreamResetException(ErrorCode.CANCEL), ConnectionShutdownException(),
            ProtocolException("unexpected end of stream"),
        )
        for (drop in drops) {
            val cause = IOException("https://example.com", drop).plainNetworkCause()
            assertEquals("$drop", EOFException::class.java, cause?.javaClass)
            assertNull("$drop", cause?.message)
        }
    }

    @Test
    fun `other errors carry no network cause`() {
        assertNull(IllegalStateException("boom").plainNetworkCause())
        assertNull(ProtocolException("Too many follow-up requests: 21").plainNetworkCause())
        assertNull(IOException("API call failed with status 500").plainNetworkCause())
    }
}
