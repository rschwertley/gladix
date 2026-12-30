package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.extension.DeezerSession.DeezerCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * [2026-12-28] auth.deezer.com/login/arl answered "Invalid Arl provided" (Crashlytics f57e8013; lyrics on a TV, 1218). NOT a verdict on the
 * login: the gateway kept working on the same ARL (measured 2026-09-12), so nothing here may latch, sign out or ask to sign in.
 * Two strings, as for DeezerGatewayException: `message` is for the user, Deezer's own text rides on toString() for the details.
 * An IOException, as it was before it had its own type.
 */
class DeezerPipeArlRefusedException(val errorText: String) : IOException("Deezer refused this request.") {
    override fun toString() = "DeezerPipeArlRefusedException(error=$errorText)"
}

/**
 * [2026-12-29] That refusal when a Made for You mix was opened: a plain message, which the car shows as it is and the app shows through
 * ExceptionUtils.getTitle. Deezer's text stays in the details ([cause]).
 */
class DeezerMixRefusedException(override val cause: DeezerPipeArlRefusedException) :
    IOException("Couldn't load this mix. Try again.", cause)

/** The refusal above: a bare string, not an object. Anything else that is not an object (an HTML page) is not one. */
internal fun String.refusesPipeArl() = !trimStart().startsWith("{") && contains("Invalid Arl", ignoreCase = true)

/**
 * [2026-12-28] THE TOKEN FOR pipe.deezer.com (lyrics, mixes, availability, track search, related artists, episode positions).
 * - Every request to Deezer reads the live credentials again, so a renewed ARL or sid is always the one sent.
 * - A token is used until it expires. It used to be dropped when the sid changed, which any deezer.getUserData can do, and the new one
 *   could then be refused while the old one was still good. Asked again [MARGIN_MS] early, or when the ARL changed; if that fails, the
 *   one held still counts for the same account until its real end.
 * - [get] with patient (lyrics and, since 2026-12-29, Made for You mixes: the two whose page shows the refusal): a refusal is asked again
 *   after each of [WAITS_MS], then the ARL is renewed once and asked a last time.
 *   After such a round has failed, the next calls ask only once for [COOL_DOWN_MS], unless the user pressed Refresh or the ARL changed.
 * - One round at a time ([round]): a second patient call refused meanwhile waits for it and takes its token or its refusal, so lyrics and
 *   a mix failing together renew once. If the call running it is cancelled, the one waiting starts its own.
 * - Not patient (track search, related artists, availability, episode positions): these fall back without a word, so they ask once, never
 *   wait for a round, and never renew.
 * - Asked with inBackground (a mix opened in the car, 2026-12-29): asks once and fails at once, as the car's folders share one lock
 *   (AndroidAutoCallback.cacheMutex) and a wait here would hold them all. The round then runs in [background], for the next try.
 * - One renewal per ARL, and none for the ARL it produced, until Deezer has given a token again.
 */
internal class PipeTokens(
    private val account: () -> DeezerCredentials,
    private val request: suspend (DeezerCredentials) -> Token,
    private val renew: suspend (DeezerCredentials) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val background: (suspend () -> Unit) -> Unit = {},
) {
    class Token(val value: String, val expiresAtMs: Long)
    private class Held(val token: Token, val arl: String, val userId: String)

    @Volatile
    private var held: Held? = null

    private class Failure(val arl: String, val atMs: Long, val refusal: DeezerPipeArlRefusedException)

    /** The last round that failed, until Deezer gives a token again. */
    @Volatile
    private var failure: Failure? = null

    private val round = Mutex()

    @Volatile
    private var renewedArl: String? = null

    /** [refused]: a token pipe did not take, never to be handed out again. [byUser]: Refresh, which skips the cool-down. */
    suspend fun get(
        patient: Boolean = false, byUser: Boolean = false, refused: String? = null, inBackground: Boolean = false,
    ): String {
        if (refused != null && held?.token?.value == refused) held = null
        fresh()?.let { return it }
        val before = failure
        val refusal = try {
            return ask()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stillValid()?.let { return it }
            if (e !is DeezerPipeArlRefusedException || (!byUser && coolingDown())) throw e
            if (inBackground && !round.isLocked) background { runCatching { sharedRound(e, before) } }
            if (inBackground || !patient) throw e
            e
        }
        return sharedRound(refusal, before)
    }

    private suspend fun sharedRound(refusal: DeezerPipeArlRefusedException, before: Failure?): String =
        round.withLock {
            fresh()?.let { return@withLock it }
            // A round that failed while this call was asking or waiting is this call's round too.
            failure?.takeIf { it !== before && it.arl == account().arl }?.let { throw it.refusal }
            fullRound(refusal)
        }

    private suspend fun fullRound(first: DeezerPipeArlRefusedException): String {
        var refusal = first
        for (wait in WAITS_MS) {
            pause(wait)
            try {
                return fresh() ?: ask()
            } catch (e: DeezerPipeArlRefusedException) {
                refusal = e
            }
        }
        if (renewOnce()) try {
            return ask()
        } catch (e: DeezerPipeArlRefusedException) {
            refusal = e
        }
        failure = Failure(account().arl, now(), refusal)
        throw refusal
    }

    private suspend fun ask(): String {
        val sent = account()
        val token = request(sent)
        held = Held(token, sent.arl, sent.userId)
        failure = null
        renewedArl = null
        return token.value
    }

    private fun fresh() = held?.takeIf { it.arl == account().arl && now() < it.token.expiresAtMs - MARGIN_MS }?.token?.value

    private fun stillValid() = held?.takeIf {
        val current = account()
        val sameAccount = current.arl == it.arl || (current.userId == it.userId && it.userId.isNotBlank() && it.userId != "0")
        current.arl.isNotEmpty() && sameAccount && now() < it.token.expiresAtMs
    }?.token?.value

    private fun coolingDown() = failure?.let { it.arl == account().arl && now() - it.atMs < COOL_DOWN_MS } == true

    // A renewal cut short (another song, no network) said nothing about the ARL, so it may run again.
    private suspend fun renewOnce(): Boolean {
        val stale = account()
        if (stale.arl == renewedArl) return false
        renewedArl = stale.arl
        val renewed = try {
            renew(stale)
        } catch (e: Exception) {
            renewedArl = null
            if (e is CancellationException) throw e
            return false
        }
        if (renewed) renewedArl = account().arl
        return renewed
    }

    companion object {
        // The token's life is about 6 minutes (measured, see DeezerApi.pipeGraphQl's notes): 30 s is a twentieth of it.
        const val MARGIN_MS = 30_000L
        const val COOL_DOWN_MS = 3 * 60_000L
        val WAITS_MS = listOf(1_000L, 3_000L)
    }
}
