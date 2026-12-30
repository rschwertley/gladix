package dev.brahmkshatriya.echo.utils

import dev.brahmkshatriya.echo.common.models.ImportType
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import dev.brahmkshatriya.echo.playback.exceptions.PlayerException
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import javax.net.ssl.SSLException

/**
 * [2026-12-28] The extension's id when this is a network failure inside another person's extension, else null (the user's
 * decision: don't report what we can't act on). App's collector asks it after the timeout gate, which already takes the plain
 * timeouts, refusals and drops, so in practice this is a TLS failure, "Broken pipe" and an extension's own timeout type.
 * Null, so still reported: Deezer (an installed copy too), Unified, the other built-in extensions, a request of our own (no
 * AppException), a playback error (PlayerException), and a burst report, whose cause is the failure it counted.
 * Anything that is not one of the types below is a possible bug and still reports, from any extension.
 */
internal fun Throwable.othersNetworkFailure(): String? {
    val chain = generateSequence(this) { it.cause }.take(MAX_CHAIN).toList()
    if (chain.any { it is HealthMonitor.TimeoutBurstException || it is PlayerException }) return null
    val extension = chain.filterIsInstance<AppException>().firstOrNull()?.extension ?: return null
    if (extension.importType == ImportType.BuiltIn || extension.id == ExtensionLoader.DEEZER_ID ||
        extension.id == UnifiedExtension.UNIFIED_ID
    ) return null
    return extension.id.takeIf { chain.any { it.isNetworkFailure() || it.isDroppedReply() } }
}

// One node. Socket errors by message, as App.isUpdateNetworkFailure: "Too many open files" is a SocketException too and would be a
// bug, and "Socket closed" is a cancelled call. ktor's request timeout is a plain IOException (ktor 3.1.0, HttpTimeout.kt:207-211),
// found by its message because the extension's R8 may rename the class.
private fun Throwable.isNetworkFailure(): Boolean = this is SSLException ||
    javaClass.simpleName.endsWith("TimeoutException") ||
    (this is IOException && message.orEmpty().startsWith("Request timeout has expired")) ||
    (this is SocketException && message.orEmpty().let { m -> SOCKET_MESSAGES.any { m.contains(it, ignoreCase = true) } })

private val SOCKET_MESSAGES =
    listOf("Broken pipe", "Connection reset", "connection abort", "Connection timed out", "unreachable")

/**
 * [2026-12-28] One node: a connection that ended before its reply did. The two OkHttp types are the HTTP/2 forms; the
 * ProtocolException is OkHttp's for a body shorter than its Content-Length.
 */
internal fun Throwable.isDroppedReply(): Boolean = this is EOFException || this is StreamResetException ||
    this is ConnectionShutdownException || (this is ProtocolException && message == "unexpected end of stream")

private const val MAX_CHAIN = 32
