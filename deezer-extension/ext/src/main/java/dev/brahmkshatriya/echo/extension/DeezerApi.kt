package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.helpers.ContinuationCallback.Companion.await
import dev.brahmkshatriya.echo.common.helpers.MediaUnavailableException
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.models.User
import dev.brahmkshatriya.echo.extension.DeezerSession.DeezerCredentials
import dev.brahmkshatriya.echo.extension.api.DeezerAlbum
import dev.brahmkshatriya.echo.extension.api.DeezerArtist
import dev.brahmkshatriya.echo.extension.api.DeezerMedia
import dev.brahmkshatriya.echo.extension.api.DeezerPlaylist
import dev.brahmkshatriya.echo.extension.api.DeezerRadio
import dev.brahmkshatriya.echo.extension.api.DeezerSearch
import dev.brahmkshatriya.echo.extension.api.DeezerShow
import dev.brahmkshatriya.echo.extension.api.DeezerTrack
import dev.brahmkshatriya.echo.extension.api.DeezerUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import okio.BufferedSource
import okio.ByteString.Companion.decodeBase64
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

// ⚠⚠ TWO STRINGS, DELIBERATELY: `message` IS FOR THE USER, `errorText` IS FOR THE LOG.
// Do not collapse them. The generic message is what reaches a snackbar, where "REQUEST_ERROR=Wrong
// parameters" would be noise; errorText is what makes a capture decidable, and dropping it would have
// left both gateway investigations exactly where they started. Precedent to avoid: ClientException
// .LoginRequired carries nothing, so it cannot distinguish "user must sign in" from "internal token went
// stale, no user action possible".
// `method` is on the exception rather than folded into the text so a future classifier can branch on it
// without re-parsing a sentence - the same reason ErrorCategory takes types rather than strings.
class DeezerGatewayException(
    val method: String,
    val errorText: String,
    // ⚠⚠ THE LANG THIS REQUEST CARRIED, ADDED 2026-10-03 FOR App.kt's deezer_gateway KEY.
    // The 1113 reports of this exception (12 events / 3 users, example at a startup feed load) could not
    // be triaged because the MESSAGE is a fixed generic string by design - see the two-strings note
    // above - and no Crashlytics key carried method or errorText, so twelve events arrived with zero
    // recoverable cause. The leading hypothesis was an unsupported gateway LANG, which nothing in a
    // report could confirm or refute. This field is the half of that question the exception can answer
    // about itself; see DeezerCountries.resolveApiLanguageTag for the fix shipped alongside it.
    // ⚠️ IT IS MEANINGFUL FOR EVERY METHOD, not only page.get. page.get carries LANG inside
    // gateway_input and deezer.pageAlbum/pageArtist/pagePlaylist/pageShow carry a `lang` param, but
    // getHeaders puts Accept-Language and Content-Language on EVERY call, so there is no gateway
    // request this does not describe.
    val lang: String,
) : Exception("Deezer refused this request.") {
    // ⚠️ FORMAT CHANGED 2026-10-03 (lang inserted). It is forwarded WHOLE by App.kt's fallback
    // arm and never parsed, so nothing reads the field order - but do not assume the old two-field
    // shape when reading an older stack trace.
    override fun toString() =
        "DeezerGatewayException(method=$method, lang=$lang, error=$errorText)"

    // ⚠⚠ CLASSIFIED HERE, BESIDE THE PARSE, NOT AT THE CALL SITES. callApi is what turns the
    // gateway's `error` object into [errorText], so this is the only place that knows the shape without
    // re-parsing it - and the house rule is to classify on an error code WE parse, never on a
    // third-party exception type. Two call sites already need the same test (artist and track radio), so
    // a string comparison in a client would have been copied before it was correct twice.
    //
    // ⚠️ "empty tracklist" IS NOT A REFUSAL, AND TREATING IT AS ONE COST 48 EVENTS / 8 USERS ON
    // 1116. `smart.getSmartRadio` answers DATA_ERROR "smart::getSmartRadio : empty tracklist for artist
    // <id>" when Deezer simply has no radio for that artist. That is the SAME ANSWER as "no tracks",
    // reported through the error channel - so it threw, surfaced the fixed "Deezer refused this request."
    // string, and filed a report, for a condition the app already knows how to handle.
    // ⚠️ AND IT LOOPED, WHICH IS WHY THE COUNT IS SO HIGH. A thrown page load sets
    // PlayerRadio.PlayResult.failed, whose doc requires a failure to be treated as TRANSIENT - play()
    // restores the prior Loaded state so the next transition retries. Permanent condition, retry
    // semantics: one artist (114420502) was re-requested on every track transition, which is also why
    // these reports correlate with aa_connected=true.
    // ⚠️ THE MATCH IS DELIBERATELY NARROW - code AND text. DATA_ERROR alone is far too broad
    // (it is the gateway's general data-layer code), and the text alone would match a future method that
    // means something else by it. Widen only against an observed error string, never pre-emptively.
    val isEmptyTracklist: Boolean
        get() = errorText.contains("DATA_ERROR", ignoreCase = true) &&
            errorText.contains("empty tracklist", ignoreCase = true)

    // ⚠⚠ ADDING THIS TRACK AGAIN IS NOT A FAILURE - THE USER'S INTENT IS ALREADY SATISFIED.
    // `playlist.addSongs` answers ERROR_DATA_EXISTS "This song already exists in this playlist", which
    // describes a playlist that is already in the state the caller asked for. The operation is
    // idempotent, so the honest result is success.
    // ⚠️ THE MULTI-PLAYLIST SAVE IS WHY SILENCE BEATS A MESSAGE. SaveToPlaylistViewModel loops
    // per playlist and emits each failure to throwFlow, so one duplicate track saved into N playlists
    // produced N "Deezer refused this request." snackbars AND N reports, while the outcome counted as
    // neither saved nor skipped. An "already in this playlist" toast per playlist would be no better in
    // a five-playlist save. If it is ever wanted, it belongs in the HOST as a `skipped` reason.
    val isAlreadyInPlaylist: Boolean
        get() = errorText.contains("ERROR_DATA_EXISTS", ignoreCase = true)

    // ⚠⚠ LIKING A SONG DEEZER ALREADY HAS LIKED IS NOT A FAILURE EITHER, AND
    // THIS IS THE SAME CODE WEARING A DIFFERENT METHOD. Reported from 1144 (Xiaomi, lang=ru):
    // deezer_gateway = `gw=favorite_song.add err=ERROR_DATA_EXISTS ("This song already exists in
    // this playlist")` reached the user as the fixed "Deezer refused this request." string and
    // filed a report, for a track that WAS liked - the heart had simply gone stale, which is the
    // Item C cache write-through fixed on 2026-10-23. It stays reachable without that bug: a song
    // liked in the Deezer app after our media-state was cached reads as unliked here.
    // ⚠️ SCOPED BY METHOD, NOT SHARED WITH [isAlreadyInPlaylist], EVEN THOUGH
    // THE CODE IS IDENTICAL. That one is consulted on playlist paths and its name would lie
    // about a favourite; this one is pinned to `favorite_*.add`, where "already exists" can only
    // mean the thing the caller asked for is already true. Do NOT widen either to the bare code:
    // the same narrow-match argument as [isEmptyTracklist].
    // ⚠️ `.add` ONLY, AND THE REMOVE SIDE IS DELIBERATELY ABSENT - SEE
    // DeezerTrack.removeFavoriteTrack. ERROR_DATA_EXISTS on a remove would be nonsense, and the
    // code Deezer answers for removing something that is not there is NOT KNOWN.
    val isAlreadyFavorite: Boolean
        get() = method.startsWith("favorite_") && method.endsWith(".add") &&
            errorText.contains("ERROR_DATA_EXISTS", ignoreCase = true)

    // ⚠⚠ THE STORED SESSION IS DEAD - THIS IS A SIGN-IN, NOT A REFUSAL. The gateway answers
    // NEED_USER_AUTH_REQUIRED "Require user auth" when the credentials we sent are no longer
    // accepted by a method that needs a user. Observed on 1118 (Crashlytics 8eb50552,
    // gw=deezer.userMenu lang=ru, at app open) where it reached the user as the fixed
    // "Deezer refused this request." string - a generic error for the one condition that has an
    // obvious remedy.
    // ⚠️ MEANING, FROM A COMMUNITY SOURCE RATHER THAN DEEZER DOCS, AND LABELLED AS SUCH:
    // d-fi/releases issue #50 (github.com/d-fi/releases/issues/50) is titled
    // "ERROR - NEED_USER_AUTH_REQUIRED,Require user auth logout" and resolves it by supplying a
    // FRESH ARL, with a follow-up noting ARLs need renewing every 4-6 months. So the code means an
    // expired/invalid ARL - the stored session, not the request. That is an ISSUE THREAD, not a
    // source line and not documentation: it corroborates the reading below, it does not establish
    // the exhaustive account-side meaning. No open-source client was found that branches on the
    // code in code (searched 2026-10-10).
    // ⚠️ WHY LoginRequired IS UNAMBIGUOUS HERE, which is what makes the conversion safe: a caller
    // reaching a gateway method either pre-checks DeezerExtension.handleArlExpiration - which throws
    // LoginRequired while arl/sid/token are empty - or holds no credentials at all. So both reachable
    // states want the same affordance: credentials we had stopped working, or there were none.
    // Neither is recoverable without the user, which is the test the LoginRequired table at
    // DeezerExtension.handleArlExpiration requires of a new throw site.
    // ⚠️ MATCHED ON THE CODE ALONE, AND THE CONTRAST WITH isEmptyTracklist ABOVE IS DELIBERATE
    // rather than inconsistent. That one needs code AND text because DATA_ERROR is the gateway's
    // general data-layer code; this key names one condition and nothing else. Requiring the sentence
    // too would let a Deezer rewording silently stop routing to the login prompt - the same argument
    // DeezerAuthRejectedException's note makes for testing a type rather than a sentence.
    val isUserAuthRequired: Boolean
        get() = errorText.contains("NEED_USER_AUTH_REQUIRED", ignoreCase = true)

    // [2026-11-14] A PLAYLIST THIS ACCOUNT CANNOT OPEN, NOT A FAULT (Crashlytics dc8c93d2, 1179: deezer_gateway
    // `gw=deezer.pagePlaylist err=PERMISSION_ERROR` "user not allowed to access playlist"). Someone else's private
    // playlist, or one made private or deleted. callApi turns it into DeezerPlaylistUnavailableException, whose message the
    // user sees and which App.kt does not report. It reaches the user from DeezerPlaylistClient.loadPlaylist and
    // DeezerRadioClient.radio's Playlist branch; the other two pagePlaylist callers (DeezerRadioClient.loadTracks and
    // radio's context branch) already swallow every error in runCatching.
    // ⚠️ MATCHED ON THE CODE, NOT DEEZER'S SENTENCE (the September rule): a rewording must not silently send it back to
    // the generic report. The code alone, as [isUserAuthRequired] argues, because it names one condition.
    // ⚠️ SCOPED TO deezer.pagePlaylist ON PURPOSE. No open-source client was found that branches on PERMISSION_ERROR
    // (dzr, d-fi-core, deemix's deezer-sdk and upstream echo-deezer-extension, searched 2026-11-14), so what it means on
    // any other method is unknown. Another method's PERMISSION_ERROR stays a DeezerGatewayException on the reported path,
    // so its first sighting arrives as a report that can say what it means. Widen only against an observed error string.
    // ⚠️ ACCEPTED EDGE CASE (the user's decision, 2026-11-14): a session that has quietly become anonymous (user "0")
    // opening the user's own private playlist may get this too, and would see "private or no longer available" rather
    // than a sign-in prompt. loadPlaylist's handleArlExpiration throws LoginRequired only for EMPTY credentials.
    val isPlaylistNotAccessible: Boolean
        get() = method == "deezer.pagePlaylist" && errorText.contains("PERMISSION_ERROR", ignoreCase = true)

    // [2026-11-16] AN ALBUM THIS ACCOUNT CANNOT OPEN (Crashlytics dc8c93d2, 1182: deezer_gateway `gw=deezer.pageAlbum lang=uk
    // err=DATA_ERROR=album::getData`, twice 6 s apart in one session). callApi turns it into DeezerAlbumUnavailableException.
    // What the answer means, from the sources the user's review cited (read 2026-11-16):
    // - Not transient by another client's rule: soulwax/gerdur-core __tests__/errors.ts:15-17, "numeric code 4 is retryable,
    //   DATA_ERROR is not" (src/lib/errors.ts:5 RETRYABLE_KEYS has no DATA_ERROR). That client's rule, not Deezer documentation.
    // - Licensing: Deezer Community thread 77050 ("Unable to load page - Album's won't load", Jul 2023, Android). A Deezer
    //   Community Manager explains albums that would not open as not licensed in the user's country. "Unable to load page" is
    //   the user's wording there, not staff's. A deleted album is the other likely cause.
    // - Capture 2026-11-16: a removed album returns exactly this error.
    // ⚠️ THE EXACT ENTRY, KEY AND VALUE, AND ONLY ON deezer.pageAlbum (the user's decision): errorText is callApi's
    // `k=v, k=v` join of the error object, so this tests for the entry `DATA_ERROR=album::getData` whole. DATA_ERROR alone is
    // the gateway's general data-layer code (see isEmptyTracklist). If Deezer renames the value, the refusal goes back to the
    // generic DeezerGatewayException report, which fails safe.
    val isAlbumNotAvailable: Boolean
        get() = method == "deezer.pageAlbum" && errorText.split(", ").any { it == "DATA_ERROR=album::getData" }

    // [2026-11-22] A TRACK DEEZER HAS REMOVED, NOT A FAULT (Crashlytics dc8c93d2, 1187, Fire TV: deezer_gateway
    // `gw=deezer.pageTrack err=DATA_ERROR=track not available`, under loadStreamableMedia's "Track not available after retries").
    // Removed tracks are routine: greyed out and skipped since 1148. callApi turns it into a bare MediaUnavailableException.
    // WHY THE SILENT SKIP MISSED IT: PlayerEventListener.onPlayerError tests `cause.rootCause`, the DEEPEST node. loadStreamableMedia
    // chains its last attempt's error, so that node was this DeezerGatewayException, whose message is the fixed "Deezer refused
    // this request." Neither the MediaUnavailableException type test nor the "not available" text test matched it (Deezer's
    // "track not available" is in errorText, not message), so it fell through to the generic emit and was reported.
    // ⚠️ NO CAUSE IS CHAINED, ON PURPOSE: chaining this exception would make it the rootCause again and undo the fix.
    // ⚠️ THE EXACT ENTRY, AND ONLY ON deezer.pageTrack, as for isAlbumNotAvailable and for the same reason. A rewording goes back
    // to the generic report, which fails safe.
    val isTrackNotAvailable: Boolean
        get() = method == "deezer.pageTrack" && errorText.split(", ").any { it == "DATA_ERROR=track not available" }
}

/**
 * [2026-12-09] THE CHOSEN DEEZER PROXY DID NOT OPEN THE TUNNEL. Seen on 1200 (Dec 9): "Connection reset" from OkHttp
 * ConnectPlan.createTunnel at the first Home load, under a region proxy, reported as an ordinary error. OkHttp gives no type for
 * this, so it is told by its frames (hasTunnelFrame) and thrown only by the interceptor in createOkHttpClient, which exists only
 * when a proxy is chosen in this extension's settings. A system or Wi-Fi proxy with "No Proxy" chosen cannot produce it: that
 * client has no interceptor, and createOkHttpClient sets no Proxy.NO_PROXY, so OkHttp's tunnel alone could not tell them apart.
 * App.kt skips reporting it (isDeezerProxyTunnelFailure); ExceptionUtils.getTitle shows deezer_proxy_not_working.
 * DeezerExtension's plainNetworkCause gives the liked-list probe its constant-message copy, as for the two createTunnel messages.
 * The original is kept as the cause for the details screen; nothing reports it.
 */
open class DeezerProxyTunnelException(
    cause: IOException, message: String = "The Deezer proxy did not open the tunnel",
) : IOException(message, cause)

/**
 * [2026-12-24] THE PROXY COULD NOT BE REACHED AT ALL (Crashlytics abd28557, 1214: a connect timeout to port 3128, counted as a Deezer
 * timeout burst). On a client with a chosen proxy, OkHttp connects to that proxy and nothing else (okhttp-jvm 5.5.1, RouteSelector
 * selectProxies), so a failed TCP connect is always the way to the proxy, never Deezer. A phone on a bad network fails the same way:
 * getTitle names the proxy only when Android says the network works. A subclass, so every DeezerProxyTunnelException check holds;
 * only DeezerTrackClient's LadderReach tells them apart, since this one is a network error the player must hold on.
 */
class DeezerProxyUnreachableException(cause: IOException) :
    DeezerProxyTunnelException(cause, "The Deezer proxy could not be reached")

// [2026-12-09] Any node of the chain thrown inside OkHttp's tunnel set-up (okhttp-jvm 5.5.1, ConnectPlan.connectTunnel and
// createTunnel, which run only for an HTTP proxy: Route.requiresTunnel). Frame names survive release: -keep class okhttp3.**.
// [CORRECTED 2026-12-24] The name matched here was "connectTunnel", which never appears: it is internal in Kotlin, so its compiled name
// has the module's suffix (1214 mapping.txt: connectTunnel$okhttp). Only its "Too many tunnel connections attempted" was missed.
private fun Throwable.hasTunnelFrame(): Boolean = hasConnectPlanFrame("createTunnel", "connectTunnel\$okhttp")

// [2026-12-24] The step before the tunnel: ConnectPlan.connectTcp, which only opens the socket.
private fun Throwable.hasConnectFrame(): Boolean = hasConnectPlanFrame("connectTcp")

private fun Throwable.hasConnectPlanFrame(vararg methods: String): Boolean =
    generateSequence(this) { it.cause }.take(8).any { node ->
        node.stackTrace.any {
            it.className == "okhttp3.internal.connection.ConnectPlan" && it.methodName in methods
        }
    }

/**
 * [2026-11-14] Deezer refused to open a playlist for this account: see DeezerGatewayException.isPlaylistNotAccessible.
 * Its own type, not a DeezerGatewayException, so it never reaches the catch sites that test those predicates, and so
 * App.kt can skip reporting it with an `is` check. Two strings, as for DeezerGatewayException: `message` is for the
 * user, `errorText` is for the log and rides on toString().
 */
class DeezerPlaylistUnavailableException(val errorText: String) :
    Exception("This playlist is private or no longer available.") {
    override fun toString() = "DeezerPlaylistUnavailableException(error=$errorText)"
}

/**
 * [2026-11-16] Deezer could not open an album for this account: see DeezerGatewayException.isAlbumNotAvailable. Its own type,
 * so it never reaches the catch sites that test DeezerGatewayException's predicates. Two strings, as for the playlist one:
 * `message` is for the user, the rest is for the log and rides on toString().
 * ⚠️ REPORTED, UNLIKE DeezerPlaylistUnavailableException (the user's decision): as ITS OWN Crashlytics issue, so a few album
 * ids can be looked up on deezer.com before that issue is muted. App.deezerGatewayDetail writes [albumId] into the
 * deezer_gateway key. Constructed at its own throw site in callApi and not chained to the DeezerGatewayException, so the
 * report's innermost cause is this type at that line rather than the gateway refusal's constructor line.
 * ⚠️ The message is byte-identical to App's DEEZER_ALBUM_UNAVAILABLE_MESSAGE (that key's fallback arm). Change both or neither.
 * [2026-11-18] It now travels as the CAUSE of a MediaUnavailableException built from the same message (see callApi), so it is
 * still the innermost cause, constructed at the same line. App.deezerGatewayDetail's fallback arm skips the wrapper for that reason.
 */
class DeezerAlbumUnavailableException(val albumId: String, val lang: String, val errorText: String) :
    Exception("This album isn’t available.") {
    override fun toString() = "DeezerAlbumUnavailableException(alb_id=$albumId, lang=$lang, error=$errorText)"
}

/**
 * Deezer accepted the request and REFUSED THE CREDENTIALS: HTTP 200 whose body carries an explicit
 * `error`. Thrown only from getArlByEmail, only when Deezer said why.
 *
 * ⚠⚠ A TYPE, NOT A STRING MATCH ON "authenticate user failed", and that is the whole design.
 * Matching the sentence would break on any rewording by Deezer and would then SILENTLY STOP routing
 * to the login prompt - the user would be back to an unexplained playback error with nothing to
 * indicate the guard had stopped firing. Same caution as requireJsonObject in this file: test for
 * what we require (an explicit error from Deezer) rather than sniffing for what we do not want.
 * ⚠⚠ TWO STRINGS, DELIBERATELY: `message` IS FOR THE USER, `errorText` IS FOR THE LOG.
 * Do not collapse them. Same rule, and the same reason, as DeezerGatewayException twelve lines
 * above: the generic message is what reaches a snackbar, where Deezer's internal wording would be
 * noise, and errorText is what makes a report decidable. It rides on toString(), so it still
 * appears in the stack trace even though it is absent from the user-facing message.
 * ⚠️ THE MESSAGE STATES WHAT HAPPENED AND CLAIMS NOTHING ABOUT WHY, and that is a
 * constraint rather than a style choice - see the unverified note below. "Deezer did not accept
 * these credentials" is true of a wrong password, a suspended account, a forced reset and a
 * region block alike. DO NOT rewrite it to say "wrong password".
 *
 * ⚠️ [REVERSED 2026-09-22] THIS MESSAGE WAS DELIBERATELY BYTE-IDENTICAL TO THE PLAIN
 * Exception IT REPLACED, AND THE REVERSAL IS ALSO DELIBERATE - neither is an oversight.
 *   WHY IT WAS: the muted Crashlytics issue would keep its grouping and its history across the
 *     moment the behaviour changed, so the fix could be judged against the same issue that
 *     motivated it rather than against a fresh one with no past.
 *   WHY IT IS NOT ANY MORE: the fix is CONFIRMED FIRING IN THE FIELD (2026-09-22 - the typed
 *     exception was raised and the retry broke, exactly as designed), so the grouping has already
 *     done its job. Forking the issue now costs a history nobody needs again; a readable message
 *     is worth more. EXPECT A NEW ISSUE TO APPEAR - that is this change, not a new defect.
 * ⚠️ NOT thrown for "no access_token in response" / "no ARL in response". Those are SHAPE
 * surprises, not refusals - Deezer said nothing - so they stay plain Exceptions and stay retryable.
 *
 * ⚠⚠ THE LOAD-BEARING ASSUMPTION IS "AUTH ERRORS ARRIVE AS HTTP 200 WITH A POPULATED `error`
 * OBJECT", AND IT IS ESTABLISHED RATHER THAN ASSUMED HERE. Two independent supports:
 *   ⚠️ ESTABLISHED JUNE 2026, not inferred from this report: "Deezer signals auth via a
 *     populated error JSON object on HTTP 200, already handled by the CSRF/ARL-refresh path - proven
 *     safe because the existing isSuccessful-before-errorObj ordering works today, WHICH MEANS AUTH
 *     ERRORS MUST BE 200." That is a proof from working behaviour, not a reading of a sample.
 *   ⚠️ AND THIS FILE'S OWN CONTROL FLOW AGREES: getToken throws ClientException.LoginRequired
 *     on 403 and "Deezer sign-in failed with status" (reworded 2026-12-24) on every other non-2xx, so the string this type replaces was only
 *     ever reachable on a 200. Rate limits, captcha walls, endpoint changes and network failures
 *     cannot produce it.
 * ⚠️ WHAT IS *NOT* ESTABLISHED, AND MUST NOT BE READ AS SETTLED: the exhaustive account-side
 * MEANING of a given error string. "authenticate user failed" is assumed to be a wrong password, but
 * a suspended account, a forced password reset or a region block could plausibly share it -
 * user_auth.php is undocumented, and deezer-py and GitHub code search were both unreachable when this
 * was written, so nothing confirms it. It does not change the handling: every one of those variants
 * means "your stored credentials no longer work, sign in again". It would change a message that
 * tried to name the cause - so do not write one.
 */
class DeezerAuthRejectedException(
    val errorText: String,
    // [2026-12-29] Refused for a login still being tried on the sign-in screen (DeezerSession.startTry): says nothing about the saved one.
    val duringTry: Boolean = false,
) : Exception(
    // ⚠️ App.kt matches this EXACT text (DEEZER_AUTH_REJECTED_MESSAGE) to keep credential
    // refusals out of Crashlytics - the type is not reachable from :app. Changing it re-enables
    // reporting silently.
    "Deezer did not accept these credentials."
) {
    override fun toString() = "DeezerAuthRejectedException(error=$errorText)"
}

/**
 * [2026-12-30] A pasted ARL that Deezer answers as a guest (USER_ID "0" or blank), so it is dead. Thrown by DeezerExtension.arlLogin only.
 * The message is shown on the sign-in screen. App.isAuthRejection keeps it out of Crashlytics, and LoginViewModel.onSmartLoginComplete
 * gives a linked TV its own message instead.
 */
class DeezerDeadArlException : Exception("This ARL is invalid or has expired. Enter a different one and try again.")

class DeezerApi(private val session: DeezerSession) {

    companion object {
        // One ARL renewal at a time, process-wide (DeezerExtension() instances each own a DeezerApi, the session is
        // shared) - see renewSessionFromArl.
        private val arlRenewal = Mutex()

        // One silent email/password re-login at a time, process-wide for the same reason - see sharedSignIn. Guards [signIn].
        private val passwordRelogin = Mutex()

        // [2026-12-29] The sign-in running now, shared by every request that needs one. In a scope of its own: skipping a song cancels
        // that song's requests, and a sign-in cut short with them was one of the ways the login was left half replaced.
        private val signInScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private var signIn: Deferred<Result<Unit>>? = null

        // The longest a sign-in runs, and so the longest a request waits for one. Below StreamableLoader's 30 s for a song.
        private const val SIGN_IN_MS = 20_000L

        // For SignInTest only, which answers Deezer's requests itself and shortens the wait. Never set in the app.
        internal var testServer: Interceptor? = null
        internal var signInMs = SIGN_IN_MS

        // ⚠️ BOTH DERIVED FROM ONE MEASURED FACT - the pipe JWT's TTL is ~6 minutes (recorded at
        // smartTracklistTrackIds before the holder existed). 30s of margin is a twentieth of that; 60s
        // would be a sixth. The FALLBACK is used only when `exp` will not parse, and is deliberately far
        // below 6 minutes: an unparseable token is a reason for less confidence, not more, and caching
        // one past its life is worse than not caching at all. If the TTL is ever re-measured, these two
        // move together - do not raise either without a new measurement to point at.
        // [2026-12-28] The margin is PipeTokens.MARGIN_MS now.
        private const val PIPE_JWT_FALLBACK_TTL_MS = 90_000L

        // The renewal behind a lyrics request (renewPipeArl): never holds its error back longer than this.
        private const val PIPE_ARL_RENEWAL_MS = 15_000L

        // ⚠️ 30, REPLACING THE GATEWAY'S nb=128 FOR THIS SECTION ONLY, AND THE CEILING IS NOT
        // ARBITRARY: AndroidAutoCallback.performSearch does take(25), and CombineExtension stops at its
        // first match, so 25 is the largest number any programmatic consumer reads. 30 leaves headroom.
        // ⚠️ STATED COST: the phone Tracks tab goes from up to 128 scrollable rows to 30. Pipe
        // exposes pageInfo.endCursor for paging, but our per-tab lambda does a single loadPage(null), so
        // nothing consumes a cursor today - restoring depth means teaching that lambda to page.
        // [CORRECTED 2026-11-07] Only for a query whose gateway Tracks section is empty; the rest keep the gateway's nb=128.
        private const val PIPE_SEARCH_TRACKS = 30

        /**
         * Ids per `tracksByIds` request in [tracksAvailability].
         *
         * ⚠⚠ 100 IS NOT A FRESH GUESS, AND THE SCHEMA CANNOT SETTLE IT.
         * `tracksByIds(ids: [String!]!)` declares no maximum and carries no `@cost` directive, so
         * there is no documented ceiling to read - checked against music-assistant/deezer-python-gql's
         * recorded schema.graphql, where the field is a bare `[Track]!`. What there IS: 117 ids
         * measured good twice on 2026-10-25 (one request, HTTP 200, 546 ms then 323 ms), and
         * GET_LIST_DATA_CHUNK in api/DeezerTrack.kt - this extension's existing id-list chunk,
         * field-proven at 100 (shipped d221f4c2, re-landed after 04c67817). Same number, same
         * reasoning, one fewer thing to defend.
         * ⚠️ IF A LARGE LIST EVER FAILS THIS IS THE FIRST SUSPECT, and the
         * answer is a capture rather than a guess - the same instruction GET_LIST_DATA_CHUNK carries.
         */
        private const val PIPE_AVAIL_CHUNK = 100

        // Overall limit per tracksByIds request (2026-11-02). The pipe client (clientNP) has no callTimeout, so a
        // hanging chunk waited out 15 s connect + 10 s reads before failing open. 117 ids measured 323-546 ms.
        private const val PIPE_AVAIL_TIMEOUT_MS = 4_000L

        // [2026-12-24] How long a podcast's episode list waits for [episodePositions], all its pages together.
        private const val EPISODE_POSITIONS_TIMEOUT_MS = 4_000L

        // How long a verdict in [availability] is reused before the id is checked again (2026-11-02).
        // [CORRECTED 2026-11-07] The 30-minute AVAIL_TTL_MS is gone: verdicts are kept on disk and never expire on their
        // own. AVAIL_RECHECK_MS is how old one may get before a load re-checks it in the background; it applies until
        // the answer arrives.
        private const val AVAIL_RECHECK_MS = 24L * 60 * 60 * 1000

        // A verdict for an id no list has shown for this long is dropped, which bounds the store (2026-11-07).
        private const val AVAIL_UNSEEN_DROP_MS = 30L * 24 * 60 * 60 * 1000

        // A verdict's seenAt moves at most this often, so a list load does not rewrite the store every time.
        private const val AVAIL_SEEN_STEP_MS = 24L * 60 * 60 * 1000

        // The extension setting that holds [availability] on disk (2026-11-07). One string, "id,1|0,checkedAt,seenAt" per
        // entry, joined by ';'. A new key if the format ever changes; an unreadable entry is skipped, never guessed.
        private const val AVAIL_STORE_KEY = "availability_verdicts_v1"

        // DeezerParser.toTrack writes this key unconditionally; a grafted row has it non-blank.
        // Named here rather than shared because app code cannot see the extension's strings and the
        // extension cannot see app code's - HistoryEntity carries its own copy for the same reason.
        private const val FALLBACK_ID_EXTRA = "FALLBACK_ID"

        // User-visible through R.string.not_playable_x. Factual, short, no id: the row already shows
        // which track it is.
        // [CORRECTED 2026-10-30] Was "Not available on Deezer". Deezer's own app says "Not available in your
        // country" for some of these, and tracksAvailability cannot tell removed from region-blocked, so it
        // is a plain "Not available". The row tap (FeedClickListener.onUnplayableClicked) shows it alone; the
        // track page header and playback errors still wrap it in not_playable_x.
        // internal, not private (2026-11-02): DeezerParser.toEpisode marks an episode with no stream URL the same way.
        internal const val NOT_AVAILABLE_REASON = "Not available"

        // Deezer picture hashes are 32 lowercase hex. See the ALB_PICTURE note at searchTracksPipe for
        // why a non-matching id yields no cover instead of a broken one.
        private val COVER_MD5 = Regex("^[0-9a-f]{32}$")

        private val json = Json {
            isLenient = true
            ignoreUnknownKeys = true
            useArrayPolymorphism = true
        }

        private const val CLIENT_ID = "447462"

        private const val CLIENT_SECRET = "a83bf7f38ad2f137e444727cfc3775cf"
    }

    private val language: String
        // ⚠⚠ GOES THROUGH THE SUPPORTED LIST - DO NOT COLLAPSE BACK TO `?:`. This read was
        // `settings.getString("lang") ?: Locale.getDefault().toLanguageTag()`, which sent the raw device
        // tag as gateway LANG for every user who never picked a language, because the default-index
        // helper writes a DIFFERENT key ("languageCode"). Full argument, and what each input now
        // returns, at DeezerCountries.resolveApiLanguageTag.
        get() = DeezerCountries.resolveApiLanguageTag(
            session.settings?.getString("lang"),
            Locale.getDefault().toLanguageTag(),
            Locale.getDefault().country
        )

    // ⚠⚠ NULLABLE, AND NULL MEANS "SEND NOTHING" - see DeezerCountries.resolveApiCountry. This
    // read was `settings.getString("country") ?: Locale.getDefault().country`, which sent an
    // unvalidated device region for every user who never picked a country, because the default-index
    // helper writes a DIFFERENT key ("countryCode"). Exactly the `lang`/`languageCode` mismatch one
    // field over.
    // ⚠️ ONE CONSUMER, VERIFIED BY GREP OVER THE MODULE: updateCountry() below. DeezerShow's
    // `country` param is NOT this - it derives a region from the language tag, which is a separate
    // defect scoped separately; see the note at DeezerShow.show.
    private val country: String?
        get() = DeezerCountries.resolveApiCountry(
            session.settings?.getString("country"),
            Locale.getDefault().country
        )

    val langCode: String
        get() = language.substringBefore("-")

    private val credentials: DeezerCredentials
        get() = session.credentials

    private val arl: String
        get() = credentials.arl

    /** False until setLoginUser has delivered the saved account (or when nobody is signed in). */
    val hasArl: Boolean
        get() = arl.isNotEmpty()

    private val sid: String
        get() = credentials.sid

    private val userId: String
        get() = credentials.userId

    private val licenseToken: String
        get() = credentials.licenseToken

    private val email: String
        get() = credentials.email

    private val pass: String
        get() = credentials.pass

    /**
     * Does this session belong to a REAL Deezer account?
     *
     * ⚠⚠ TWO VALUES MEAN "NOBODY", AND BOTH ARE REACHABLE. Blank is the stored
     * default (DeezerSession's DeezerCredentials("", "", ...)), i.e. before any credential
     * hydration. "0" is what deezer.getUserData answers for an ANONYMOUS session - a dead ARL
     * that Deezer accepted as a guest - and it arrives through the normal success path, so
     * nothing upstream treats it as a failure.
     * ⚠️ 1146 (ru, SM-G781B): user_id=0 on favorite_song.getList was refused
     * with UNKNOWN=No loved track playlist for user "0" - Deezer correctly saying a guest has no
     * Loved Tracks - and that refusal failed a track's PREPARE. Asking here costs nothing and is
     * independent of Deezer's wording, which an error-text match would not be.
     * ⚠️ NOT CONSULTED INSIDE getTracks(). The library's Tracks tab must keep
     * surfacing the real refusal to a user who is looking at their own library; only the two
     * best-effort membership probes short-circuit. See DeezerExtension.isTrackLoved.
     */
    val hasUserId: Boolean
        get() = userId.isNotBlank() && userId != "0"

    private fun createOkHttpClient(useProxy: Boolean, login: Boolean = false): OkHttpClient {
        val configuredProxy = session.settings
            ?.getString("proxy")
            .takeIf { !it.isNullOrEmpty() }
        return OkHttpClient.Builder().apply {
            connectTimeout(15, TimeUnit.SECONDS)
            readTimeout(10, TimeUnit.SECONDS)
            writeTimeout(15, TimeUnit.SECONDS)
            // API-only clients (proxy or login path) get a hard per-call ceiling so a stalled
            // Deezer endpoint cannot block stream preparation indefinitely. The no-proxy client
            // (clientNP) is also used for audio streaming where the body read takes minutes, so
            // callTimeout is intentionally omitted there.
            if (useProxy || login) callTimeout(25, TimeUnit.SECONDS)
            testServer?.let { addInterceptor(it) }
            if (useProxy && configuredProxy != null) {
                val proxy = if (login && configuredProxy != "uk2.proxy.murglar.app") "uk1.proxy.murglar.app" else configuredProxy
                // [2026-12-23] No certificate check, on purpose: the region proxies need it (25812ce), and only a picked proxy gets it. Kept 2026-11-14, see Declined in the user's removed-and-dead-features.md.
                sslSocketFactory(createTrustAllSslSocketFactory(), createTrustAllTrustManager())
                hostnameVerifier { _, _ -> true }
                proxy(
                    Proxy(
                        Proxy.Type.HTTP,
                        InetSocketAddress.createUnresolved(proxy, 3128)
                    )
                )
                // [2026-12-09] Only on a client with a chosen proxy: see DeezerProxyTunnelException.
                // [2026-12-24] A cancelled call says nothing about the proxy, so it is passed on as it is. That includes a call
                // OkHttp cancelled itself at the 25 s callTimeout above.
                addInterceptor { chain ->
                    try {
                        chain.proceed(chain.request())
                    } catch (e: IOException) {
                        throw when {
                            chain.call().isCanceled() -> e
                            e.hasTunnelFrame() -> DeezerProxyTunnelException(e)
                            e.hasConnectFrame() -> DeezerProxyUnreachableException(e)
                            else -> e
                        }
                    }
                }
            }
        }.build()
    }

    private fun createTrustAllSslSocketFactory(): SSLSocketFactory {
        val trustAllCerts = arrayOf<TrustManager>(createTrustAllTrustManager())
        val sslContext = SSLContext.getInstance("SSL")
        sslContext.init(null, trustAllCerts, java.security.SecureRandom())
        return sslContext.socketFactory
    }

    @Suppress("TrustAllX509TrustManager", "CustomX509TrustManager")
    private fun createTrustAllTrustManager(): X509TrustManager {
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        }
    }

    val client: OkHttpClient  by lazy { createOkHttpClient(useProxy = true) }
    val clientLog: OkHttpClient by lazy { createOkHttpClient(useProxy = true , true) }
    val clientNP: OkHttpClient by lazy { createOkHttpClient(useProxy = false) }

    private val staticHeaders: Headers by lazy {
        Headers.Builder().apply {
            add("Accept", "*/*")
            add("Cache-Control", "max-age=0")
            add("Connection", "keep-alive")
            add("Content-Type", "application/json")
            add("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/79.0.3945.130 Safari/537.36")
            add("X-User-IP", "1.1.1.1")
            add("x-deezer-client-ip", "1.1.1.1")
        }.build()
    }

    private fun String.sanitizeHeader() = replace("\n", "").replace("\r", "").trim()

    private fun getHeaders(method: String?, sent: DeezerCredentials): Headers {
        val safeArl = sent.arl.sanitizeHeader()
        val safeSid = sent.sid.sanitizeHeader()
        return staticHeaders.newBuilder().apply {
            if (method != "user.getArl") {
                add("Cookie", "arl=$safeArl; sid=$safeSid")
            } else {
                add("Cookie", "sid=$safeSid")
            }
            add("Accept-Language", "$language,*")
            add("Content-Language", language)
            add("x-deezer-user", sent.userId.sanitizeHeader())
        }.build()
    }

    private fun Headers.sid() = lastOrNull { it.second.startsWith("sid=") }?.second?.substringAfter("sid=")?.substringBefore(";")

    /**
     * [2026-12-29] A deezer.getUserData answer holds a session: a sid (Set-Cookie) and its token (checkForm). They are only good together,
     * so both are saved, from this answer, in one step (DeezerSession.keepSession). callApi used to save the sid alone, and
     * handleArlExpiration and lovedTracksId drop the rest, so the next request paired one session's sid with another's token.
     * Measured signed out on 2026-12-29: for a session it no longer knows, Deezer keeps the sid and gives a NEW checkForm, and the old one
     * is then "Invalid CSRF token".
     * ⚠️ A SIGNED-OUT ANSWER (user "0") IS NOT SAVED OVER A REAL LOGIN: the pair would be good, for a visitor, and nothing would sign in again.
     * Returns the login this answer belongs to, for makeUser.
     */
    private fun keepSession(sent: DeezerCredentials, headers: Headers, result: JsonObject): DeezerCredentials {
        val results = result["results"].objOrNull() ?: return sent
        val token = (results["checkForm"] as? JsonPrimitive)?.contentOrNull ?: return sent
        val answered = sent.copy(sid = headers.sid() ?: sent.sid, token = token)
        val visitor = results["USER"].objOrNull()?.userId().let { it.isNullOrBlank() || it == "0" }
        val realLogin = sent.userId.isNotBlank() && sent.userId != "0"
        if (!visitor || !realLogin) session.keepSession(sent, answered.sid, token)
        return answered
    }

    suspend fun callApi(
        method: String,
        paramsBuilder: JsonObjectBuilder.() -> Unit = {},
        gatewayInput: String? = "",
        np: Boolean = false,
        // True on the one retry after renewSessionFromArl, so a session that still fails is not renewed again.
        arlRenewed: Boolean = false,
        // True on the one retry after reloginWithStoredPassword, so a call still refused asks to sign in instead of looping.
        passwordRenewed: Boolean = false,
        // [2026-12-29] For deezer.getUserData: the login its answer belongs to (keepSession).
        onSession: (DeezerCredentials) -> Unit = {},
    ): JsonObject = withContext(Dispatchers.IO) {
        // [2026-12-29] One login for the whole request, token and cookies: read one by one, they could come from two.
        val sent = session.credentials
        // The token THIS request carries, so a renewal can tell whether another call already replaced it.
        val usedToken = sent.token
        val url = HttpUrl.Builder()
            .scheme("https").host("www.deezer.com")
            .addPathSegments("ajax/gw-light.php")
            .addQueryParameter("method", method)
            .addQueryParameter("input", "3")
            .addQueryParameter("api_version", "1.0")
            .addQueryParameter("api_token", usedToken)
            .apply {
                if (!gatewayInput.isNullOrEmpty()) {
                    addQueryParameter("gateway_input", gatewayInput)
                }
            }
            .build()

        val requestBody =  encodeJson(paramsBuilder).toRequestBody()
        val request = Request.Builder()
            .url(url)
            .apply {
                if (method != "user.getArl") {
                    post(requestBody)
                } else {
                    get()
                }
                headers(getHeaders(method, sent))
            }
            .build()

        val clientB = if (np) clientNP else client

        clientB.newCall(request).await().use { response ->
            // Status gate BEFORE decode: an HTTP error with an empty/garbage body now surfaces as a
            // clean status error instead of a JsonDecodingException. The CSRF/errorObj/ARL-refresh
            // path below is unchanged - those errors are HTTP 200 with an error object, so they pass
            // this gate exactly as before.
            // ⚠️ DeezerExtension.CALL_API_STATUS_403 matches this text at 403, to give Deezer's refusal its own report, and so does the
            // app's PlayerEventListener.DEEZER_GATEWAY_403_MESSAGE (the Refused skip family, 2026-12-09). Change all three or none.
            // [2026-12-09] CRASHLYTICS FILES THIS UNDER THE WRONG TITLE. Every throw in this withContext block is grouped
            // under one issue, DeezerApi$callApi$3, titled from its first event: "Please re-login (Best use User + Pass
            // method)", whose throw was removed in 7abca110 (2026-11-01, build 1161). From 1161 on, that issue holds single
            // gateway 403s from this line, muted on purpose (2026-12-09). Runs of three report separately as
            // HealthMonitor.ConsecutiveSkipRefusedException, which is watched.
            if (!response.isSuccessful) throw Exception("API call failed with status ${response.code}")
            val result = response.body.source().let {
                decodeJsonStream(it, response.code)
            }

            if (method == "deezer.getUserData") onSession(keepSession(sent, response.headers, result))

            // ⚠️ THIS BRANCH IS A CSRF HANDLER, NOT A GENERAL ERROR HANDLER — AND THAT IS DELIBERATE.
            // It was written for VALID_TOKEN_REQUIRED specifically; the @Suppress("KotlinConstantConditions")
            // it once carried was added because `result["error"] is JsonObject` looked constant to the
            // compiler and was recorded as "genuinely reachable — Deezer returns JsonObject for CSRF
            // VALID_TOKEN_REQUIRED errors". It does its job correctly. The problem is that a SINGLE-PURPOSE
            // handler sits at the position where a GENERAL one is also needed, so the chokepoint READS as
            // guarded: every other gateway rejection falls past it and `result` is returned as if it were
            // data. Do not "finish" this branch — it is not unfinished. The general check goes BELOW it, and
            // below is load-bearing: the CSRF arm re-logins and re-enters callApi, and a general check
            // placed first would pre-empt that retry.
            val errorObj = result["error"] as? JsonObject
            if (errorObj != null) {
                if (errorObj["VALID_TOKEN_REQUIRED"]?.jsonPrimitive?.content?.contains("Invalid CSRF token") == true) {
                    if (email.isEmpty() && pass.isEmpty()) {
                        // ⚠⚠ ARL-ONLY SESSION: RENEW FROM THE ARL, DO NOT GIVE UP (2026-11-01). The linked TV and a
                        // pasted ARL have no email/password, and this used to latch isArlExpired and throw "Please
                        // re-login" on the first stale CSRF token - so ~a day after a TV link (the gateway session,
                        // sid + checkForm, expires; the stored ones are also reused on every cold start via
                        // setLoginUser) Search, playback and song actions said login required while the ARL was
                        // never re-checked. Now a fresh sid + checkForm is fetched from the ARL and the call retried
                        // once; only Deezer serving the ARL as a guest latches and asks to sign in.
                        // [CORRECTED 2026-11-01] Was `isArlExpired(true); throw Exception("Please re-login (Best use
                        // User + Pass method)")` with no renewal.
                        if (!arlRenewed && renewSessionFromArl(usedToken))
                            return@withContext callApi(method, paramsBuilder, gatewayInput, np, arlRenewed = true, onSession = onSession)
                        if (arlRenewed) throw Exception("Deezer refused a freshly renewed session (Invalid CSRF token)")
                        session.isArlExpired(true)
                        throw ClientException.LoginRequired()
                    } else {
                        // ⚠⚠ THE ENCLOSING CSRF BRANCH IS PROTECTED BY TWO PRIOR SESSIONS - DO
                        // NOT DELETE IT ON THE COMPILER'S ADVICE. K2 flags
                        // `result["error"] is JsonObject` as always-false; it was SUPPRESSED rather
                        // than removed, because Deezer genuinely returns a JsonObject for CSRF
                        // VALID_TOKEN_REQUIRED errors and "removing it would silently break session
                        // re-auth". The conversion below now DEPENDS on this branch executing, so a
                        // deletion would take the login prompt with it - and the symptom would be the
                        // old one returning: an unexplained playback error instead of a sign-in.
                        //
                        // ⚠⚠ THIS IS WHERE A SILENT RE-LOGIN ACTUALLY HAPPENS, AND THEREFORE
                        // WHERE A REFUSED ONE MUST BE TRANSLATED. Traced from a real report rather
                        // than assumed: build 1106, cold start, 80-track queue restoring, surfacing as
                        //     IOException: Login failed: authenticate user failed error in Deezer
                        //       at StreamableMediaSource.maybeThrowSourceInfoRefreshError
                        //     Caused by: ... at DeezerApi.getArlByEmail
                        // getArlByEmail's ONLY non-recursive caller is onLogin, and onLogin is reached
                        // from exactly two places: the login screen, and THIS line. So a playback-time
                        // refusal can only have come through here - loadTrack -> callApi -> stale CSRF
                        // -> silent re-login -> refused.
                        // ⚠️ DO NOT PUT THIS GUARD ON handleArlExpiration's makeUser() BRANCH
                        // INSTEAD - IT WOULD BE INERT THERE. That branch calls makeUser(), which never
                        // calls getArlByEmail; it reaches a re-login only by coming back through THIS
                        // line, where the conversion has already happened. A guard there would look
                        // correct, compile, and never fire.
                        // WHAT THE USER GETS: ClientException.LoginRequired is wrapped by the host into
                        // AppException.LoginRequired, which ExceptionUtils.getTitle renders as a
                        // LOCALIZED message naming the extension, with a SIGN IN action attached by
                        // getMessage. A raw ClientException has no branch there and would render as
                        // "Error: LoginRequired" with only a View button - so throwing the wrapped form
                        // is what produces the prompt, not a hope about how it renders.
                        // ⚠️ AND IT NEEDS NO CHANGE TO LoginRequired's CONTRACT. The recorded gap
                        // - that LoginRequired carries nothing, so it cannot separate "user must sign
                        // in" from "internal token went stale, no user action possible" - is about
                        // handleArlExpiration's `else if (isArlExpired)` branch, where credentials are
                        // ABSENT. THIS IS A DIFFERENT BRANCH: reaching here proves email and pass were
                        // present, were used, and were refused. That is unambiguously "sign in again",
                        // which is the one case where carrying nothing is fine - there is nothing left
                        // to disambiguate. So the ABI problem that blocked the host-layer fix (a new
                        // LoginRequired subtype is additive and binary-compatible, but an optional
                        // field with a default is binary-INCOMPATIBLE because Kotlin compiles the
                        // zero-arg <init>()V away - and adoption is a behavioural change per
                        // extension, not a recompile) does not arise: this throws the EXISTING type.
                        // The September conclusion was right about the HOST layer and wrong to read as
                        // closing the question - the extension could already express it.
                        //
                        // [CORRECTED 2026-12-29] The re-login itself, and the refusal's translation, are in [reloginWithStoredPassword]
                        // now, shared with NEED_USER_AUTH_REQUIRED below. It ran here (DeezerExtension().passwordLogin, then setLoginUser)
                        // ONCE FOR EVERY REQUEST refused, on the login in use: each first swapped in a signed-out visitor's sid, which
                        // refused the others in turn. One expired session measured 3 to 66 sign-ins on a fake server, 25 on the Moto during 40 skips.
                        // The retry goes without np, as it always has here.
                        if (passwordRenewed && session.credentials.token == usedToken)
                            throw Exception("Deezer refused a freshly renewed session (Invalid CSRF token)")
                        reloginWithStoredPassword(sent, "csrf", method)
                        return@withContext callApi(method, paramsBuilder, gatewayInput, passwordRenewed = true, onSession = onSession)
                    }
                }
            }

            // ⚠️ LOG-ONLY DETECTION, 2026-09-07. DOES NOT THROW YET, BY DESIGN. This measures how often a
            // gateway REJECTION reaches a caller disguised as data, before anything changes behaviour on a
            // chokepoint that all 44 callApi sites pass through.
            //
            // WHY THIS EXISTS: a rejected request is currently indistinguishable from an empty one. Measured
            // on 2026-09-07 — page.get for PAGE="smarttracklist/<id>" returns
            //   rootKeys=[error, results, payload]
            //   error={"REQUEST_ERROR":"Page type smarttracklist does not exist"}
            //   results={}
            // and DeezerPlaylistClient.smartTracklistTracks read that as "sections=0", i.e. an empty mix. Two
            // investigation rounds went into guessing a response shape while the server's refusal sat unread
            // in a sibling key.
            //
            // THE STRONGEST ARGUMENT FOR FIXING IT HERE RATHER THAN AT THE NEXT CALLER WHO NOTICES: SOMEONE
            // ALREADY FIXED IT LOCALLY. DeezerPlaylistClient.loadTracks (the playlistSongs branch) carries a
            // hand-rolled version with a comment naming the defect verbatim — "callApi returns non-CSRF
            // errors un-thrown" — extracting Deezer's message and throwing. One caller solved it; the other
            // 43 did not. AND ITS RULE WOULD HAVE MISSED THIS CASE: it triggers on `results` ABSENT, while the
            // capture above has `results` PRESENT AND EMPTY. A local fix written against the one shape its
            // author happened to see is exactly why a chokepoint fix is worth the higher bar.
            //
            // ⚠️ AND THIS IS A DELIBERATE DEPARTURE FROM A HOUSE POLICY, NOT A CORRECTION OF SLOPPINESS.
            // This extension deliberately makes every JsonObject/JsonArray cast safe so that unexpected field
            // shapes are silently skipped — that policy is right for PARSING, where a field we do not
            // recognise should not take down a page. It is wrong ONE LAYER UP: A REJECTION IS NOT AN
            // UNEXPECTED SHAPE, IT IS THE SERVER SAYING NO. Do not "restore consistency" here by
            // re-swallowing it; the inconsistency is the point, and it is scoped to this one check.
            //
            // WHAT THE DATA DECIDES — TWO CANDIDATE RULES, and `resultsUsable` below is the field that
            // separates them:
            //   RULE A — fire when `results` is ABSENT. The existing PlaylistClient precedent. Near-zero
            //            risk, and would NOT have caught the smarttracklist case.
            //   RULE B — fire when `error` is a JsonObject with >= 1 entry (what is logged here). Catches it.
            //            Deezer's success responses conventionally carry `"error": []`, and the `as?
            //            JsonObject` cast above already yields null for an array, so the common benign shape
            //            is excluded by construction. What is NOT known from our tree is whether any SUCCESS
            //            response carries a non-empty error OBJECT. That is the entire risk, and it is
            //            measurable rather than arguable — hence this build.
            //
            // PREDICTIONS, STATED BEFORE THE RUN so the log cannot come back "unclear":
            //   Every hit has resultsUsable=false and names a real refusal (REQUEST_ERROR, quota, geo)
            //     -> Rule B is safe. Next build turns this into a throw carrying `errorText`.
            //   ANY hit has resultsUsable=true on content that actually rendered — a playable album, a
            //     populated playlist — -> RULE B IS WRONG. Narrow to Rule A plus an explicit REQUEST_ERROR
            //     case, and record which method produced the benign hit.
            //   No hits at all across normal use -> the rejection path is rarer than the smarttracklist case
            //     suggested; re-run while deliberately touching a region-locked or pulled item before
            //     concluding anything.
            //
            // WHEN THIS BECOMES A THROW, THE MESSAGE IS A CONSTRAINT, NOT A NICETY. It must CARRY Deezer's
            // own text, attached rather than substituted: a generic user-facing string for the UI, with
            // `errorText` on the exception for the log and Crashlytics. The precedent is ClientException
            // .LoginRequired, which "carries nothing — no message, no fields" and so cannot distinguish "user
            // must sign in" from "internal token went stale, no user action possible". A typed failure that
            // drops the detail would have left this investigation exactly where it started: the entire value
            // of the capture above was the sentence "Page type smarttracklist does not exist".
            if (errorObj != null && errorObj.isNotEmpty()) {
                val errorText = runCatching {
                    errorObj.entries.joinToString { (k, v) ->
                        "$k=${(v as? JsonPrimitive)?.contentOrNull ?: v.toString()}"
                    }
                }.getOrNull() ?: "<unreadable>"
                val resultsElement = result["results"]
                val resultsUsable = when (resultsElement) {
                    null, is JsonNull -> false
                    is JsonObject -> resultsElement.isNotEmpty()
                    is JsonArray -> resultsElement.isNotEmpty()
                    else -> true
                }
                // ⚠⚠ PERMANENT (2026-09-12). It began as the Rule-A/Rule-B probe and was kept
                // when the throw shipped, for the reason below rather than by omission.
                // ⚠⚠ THE LOG LINE STAYS ALONGSIDE THE THROW, AND THAT IS NOT BELT-AND-BRACES.
                // The most frequent real trigger lands on a path that SWALLOWS the throw - see below - so
                // without this line those refusals become invisible again, which is the exact defect this
                // whole probe exists to remove. The throw serves the surfacing paths; the log serves the
                // swallowing ones. Two audiences, two mechanisms.
                // lang= mirrors the field now on the exception, so the logcat line and the
                // deezer_gateway Crashlytics key cannot disagree about the same request.
                println(
                    "GladixDeezer GATEWAY-ERROR method=$method lang=$langCode " +
                        "resultsUsable=$resultsUsable error=${errorText.take(300)}"
                )
                // ⚠⚠ [FLIPPED 2026-09-12] RULE B CONFIRMED BY MEASUREMENT, NOT BY ARGUMENT.
                // Thirteen samples across two sessions, zero counter-examples:
                //   1x  page.get          REQUEST_ERROR=Page type smarttracklist does not exist
                //   12x deezer.pageTrack  REQUEST_ERROR=Wrong parameters   (one playlist and the album
                //                         behind it, containing tracks that will not play. WHY they will
                //                         not play is NOT KNOWN and is deliberately not asserted here -
                //                         what matters for Rule B is that the gateway refused and the
                //                         results were unusable every time.)
                // Every hit resultsUsable=false. NO PARTIAL-FAILURE SHAPE WAS EVER OBSERVED - no response
                // carried a non-empty `error` object alongside usable `results`, which was the entire risk.
                // ⚠️ THE SAMPLE IS LARGER THAN THIRTEEN, AND THAT IS THE ARGUMENT THAT ACTUALLY
                // CARRIED IT. This is a NEGATIVE test: it fires only when `error` is a non-empty object, so
                // every gateway call that did NOT log proved its own response carried the benign shape.
                // A full browsing session - Home, albums, artists, search, playback - is hundreds of calls
                // through this one chokepoint, every one an implicit negative that passed. Counting only
                // the positives understates the evidence by orders of magnitude.
                //
                // ⚠️ MESSAGE SPLIT AS THE NOTE ABOVE REQUIRES: a generic user-facing string, with
                // Deezer's own sentence ATTACHED rather than substituted. The LoginRequired precedent is
                // what this is avoiding - a typed failure that carries nothing cannot tell "signed out"
                // from "token went stale", and the whole value of the two captures above was the literal
                // text "Page type smarttracklist does not exist".
                // ⚠⚠ ONE EXIT BEFORE THE GENERIC ONE. It uses the CLASSIFIER rather than a second string
                // test, so the exception is constructed either way and the rule stays beside the parse - see
                // isUserAuthRequired for what the code means and where that reading comes from.
                // ⚠⚠ deezer.getUserData IS EXCLUDED, AND THAT EXCLUSION IS THE WHOLE REASON THIS SHIPS.
                // It is the LOGIN FLOW'S ONLY GATEWAY METHOD: makeUser calls callApi("deezer.getUserData") and
                // nothing else in that flow goes through callApi at all (getSid and getArlByEmail build their
                // own requests, which is why DeezerAuthRejectedException exists separately). Four entry points
                // reach it - DeezerExtension.onLogin on BOTH branches, webViewRequest.onStop, and
                // getCurrentUser - and converting there would hand a user who is ALREADY ON THE LOGIN SCREEN,
                // having just submitted credentials, a snackbar whose action is Sign In: LoginViewModel.afterLogin
                // emits the failure to throwFlow, and AppException.LoginRequired renders with that action. A
                // circular prompt replacing a readable error, and it would also suppress the report, because
                // App.kt skips recordException for anything isLoginRequired() matches.
                // ⚠️ IT IS NOT A LOCKOUT AND THE DISTINCTION IS WORTH KEEPING STRAIGHT: afterLogin clears
                // loading on both arms and nothing latches, so 1108 does not repeat. The exclusion is about the
                // prompt being USELESS there, not about getting trapped.
                // ⚠️ WHAT THE EXCLUSION COSTS, NAMED: a dead session surfacing through handleArlExpiration ->
                // makeUser keeps the generic string. That case is already converted when Deezer answers
                // "Invalid CSRF token" in the branch above, so the gap is narrow and known rather than silent.
                // ⚠️ TOUCHES NO SESSION STATE. Not credentialsRejected (the CSRF catch above is its only
                // writer, and its meaning is "a silent re-login was refused", which this is not), and not
                // isArlExpired (which would drive a re-login on the next call - arguably better, but a separate
                // decision on the path 1108 came from).
                // ⚠️ AND IT CANNOT STRAND EXTENSION SELECTION: onExtensionSelected is
                // `runCatching { handleArlExpiration() }` and swallows everything, so this cannot escape the
                // Injectable injection block.
                val gatewayError = DeezerGatewayException(method, errorText, langCode)
                if (gatewayError.isUserAuthRequired && method != "deezer.getUserData") {
                    // ARL-only session (2026-11-01): the same renewal as the CSRF branch above, once, before asking
                    // to sign in - an expired gateway session can answer this way too. Email/password sessions are
                    // unchanged. A renewed session that still gets this is a real refusal for the method: sign in,
                    // without latching (the ARL itself just passed).
                    if (!arlRenewed && email.isEmpty() && pass.isEmpty() && method != "user.getArl") {
                        if (renewSessionFromArl(usedToken))
                            return@withContext callApi(method, paramsBuilder, gatewayInput, np, arlRenewed = true, onSession = onSession)
                        session.isArlExpired(true)
                    }
                    // [2026-11-11] EMAIL/PASSWORD SESSIONS: ONE SILENT RE-LOGIN WITH THE STORED CREDENTIALS, THEN ONE RETRY.
                    // Before this, an expired ARL answering NEED_USER_AUTH_REQUIRED went straight to "Sign in" with the
                    // email and password sitting in the session - seen on 1177 as Search asking to sign in. Only the
                    // "Invalid CSRF token" answer above re-logged in. Same re-login as that branch ([reloginWithStoredPassword]).
                    // NOT for user.getArl: getArlByEmail calls it inside the re-login itself. deezer.getUserData, the login
                    // flow's method (onLogin, makeUser, webViewRequest.onStop, getCurrentUser), is excluded above. Nothing
                    // here runs from setLoginUser or onExtensionSelected (the 1108 rule): they make no gateway call.
                    // NEVER LOOPS: the retry carries passwordRenewed, and a second answer like this is a sign-in.
                    if (!passwordRenewed && !arlRenewed && email.isNotEmpty() && pass.isNotEmpty() &&
                        method != "user.getArl"
                    ) {
                        reloginWithStoredPassword(sent, "auth", method)
                        return@withContext callApi(method, paramsBuilder, gatewayInput, np, passwordRenewed = true, onSession = onSession)
                    }
                    throw ClientException.LoginRequired()
                }
                // [2026-11-14] After the auth exit, so NEED_USER_AUTH_REQUIRED still goes to re-login and Sign in. See
                // DeezerGatewayException.isPlaylistNotAccessible.
                if (gatewayError.isPlaylistNotAccessible) throw DeezerPlaylistUnavailableException(errorText)
                // [2026-11-16] See DeezerGatewayException.isAlbumNotAvailable. The id is read back from this request's own
                // params (DeezerAlbum.album's builder puts alb_id; rebuilding it only reads langCode). Not the gateway error as
                // a cause: see DeezerAlbumUnavailableException for why it must not be.
                // [2026-11-18] Thrown as the cause of a MediaUnavailableException, so the media page shows its calm
                // removed-item state (MediaHeaderAdapter.Error) for any extension. A wrap, not a subclass: :common stays
                // final, and album errors never reach PlayerEventListener's rootCause check (api.album has no playback caller).
                if (gatewayError.isAlbumNotAvailable) {
                    val albumId = (buildJsonObject(paramsBuilder)["alb_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val unavailable = DeezerAlbumUnavailableException(albumId, langCode, errorText)
                    throw MediaUnavailableException(unavailable.message.orEmpty(), unavailable)
                }
                // [2026-11-22] See DeezerGatewayException.isTrackNotAvailable. Bare, so it is the player's rootCause: the Unavailable
                // skip, with nothing reported. Every pageTrack caller (the ladder's token refresh, loadTrack's re-fetch, track info,
                // radio) now sees the same type the ladder already throws for an unplayable song.
                if (gatewayError.isTrackNotAvailable) throw MediaUnavailableException(NOT_AVAILABLE_REASON)
                throw gatewayError
            }
            result
        }
    }

    //<============= Login =============>

    suspend fun makeUser(email: String? = null, pass: String? = null): List<User> {
        val userEmail = email ?: this.email
        val userPass = pass ?: this.pass
        val userList = mutableListOf<User>()
        // [2026-12-29] arl, sid and token below all from this one request (keepSession), not from whatever is in use when it ends.
        var answered = session.credentials
        val jObject = callApi("deezer.getUserData", onSession = { answered = it })
        val userResults = jObject["results"]
            ?: throw Exception("getUserData failed: no results in response")
        val userResultsObj = userResults as? JsonObject
            ?: throw Exception("getUserData failed: results is not an object — session may be invalid")
        val userObject = userResultsObj["USER"]
            ?: throw Exception("getUserData failed: no USER object — session may be expired")
        val token = (userResultsObj["checkForm"] as? JsonPrimitive)?.contentOrNull
            ?: throw Exception("getUserData failed: no checkForm token")
        val userId = (userObject.jsonObject["USER_ID"] as? JsonPrimitive)?.contentOrNull
            ?: throw Exception("getUserData failed: no USER_ID — guest or expired session")
        val licenseToken = (userObject.jsonObject["OPTIONS"] as? JsonObject)
            ?.get("license_token")?.let { (it as? JsonPrimitive)?.contentOrNull } ?: ""
        val name = (userObject.jsonObject["BLOG_NAME"] as? JsonPrimitive)?.contentOrNull ?: ""
        val cover = (userObject.jsonObject["USER_PICTURE"] as? JsonPrimitive)?.contentOrNull ?: ""
        val user = User(
            id = userId,
            name = name,
            cover = "https://cdn-images.dzcdn.net/images/user/$cover/100x100-000000-80-0-0.jpg".toImageHolder(),
            extras = mapOf(
                "arl" to answered.arl,
                "user_id" to userId,
                "sid" to answered.sid,
                "token" to token,
                "license_token" to licenseToken,
                "email" to userEmail,
                "pass" to userPass
            ) + loginSourceExtra()
        )
        userList.add(user)
        return userList
    }

    /**
     * The account's Loved Tracks playlist id (USER.LOVEDTRACKS_ID), so DeezerPlaylistClient.loadPlaylist can protect
     * that list (2026-10-30). Read the way deezer-py's Deezer._post_login reads it (gitlab.com/RemixDev/deezer-py,
     * deezer/__init__.py:139). Null when absent, blank or "0".
     * ⚠⚠ CALLED ONLY FROM DeezerExtension.lovedTracksIdOrNull, LAZILY FROM AN OWNED
     * PLAYLIST'S OPEN (DeezerPlaylistClient.loadPlaylist). Never from
     * setLoginUser, onExtensionSelected, onLogin or any injection path: a throw there is the 1108 lockout
     * (see onExtensionSelected). makeUser's own getUserData is not used for this because a healthy launch
     * never runs makeUser (handleArlExpiration calls it only when credentials are missing).
     * ⚠️ FAMILY SUB-ACCOUNTS ARE LEFT OUT, DELIBERATELY. deezer-py takes a child's id from each child
     * entry of a separate family-accounts call (__init__.py:127); this reads USER only, so a sub-account
     * session gets whatever USER carries. Revisit only if a family user reports the wrong list.
     * Side effects of the call itself: callApi saves the session in this method's answer (keepSession), and a
     * gateway refusal arrives as a plain DeezerGatewayException (getUserData is excluded from the
     * LoginRequired conversion) - the caller treats any failure as "not known".
     */
    suspend fun lovedTracksId(): String? {
        val user = callApi("deezer.getUserData")["results"].objOrNull()?.get("USER").objOrNull()
        return (user?.get("LOVEDTRACKS_ID") as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() && it != "0" }
    }

    // [2026-12-24] MAY STOP WORKING IF DEEZER CLOSES ITS DEVELOPER PLATFORM (Deezer staff, Dec 19: planned for January 2027,
    // since then "reviewing the timeline and approach", so likely but not confirmed, no date). Deezer named api.deezer.com and
    // developers.deezer.com, not connect.deezer.com, which getToken asks with an app id: "may", not "will". It would end
    // email/password sign-in, a TV linked with a password, and the silent re-logins (callApi's CSRF branch,
    // reloginWithStoredPassword, userForPairing).
    // NOT AFFECTED: web sign-in (DeezerExtension.webViewRequest) and ARL sign-in use www.deezer.com only. A web sign-in with a
    // typed password does come here for its silent re-login later. Left as it is (the user's decision).
    suspend fun getArlByEmail(mail: String, password: String, remainingAttempts: Int = 3) {
        try {
            // Get SID
            getSid()

            val md5Password = md5(password)

            val params = mapOf(
                "app_id" to CLIENT_ID,
                "login" to mail,
                "password" to md5Password,
                "hash" to md5(CLIENT_ID + mail + md5Password + CLIENT_SECRET)
            )

            // Get access token
            val responseJson = getToken(params, sid)
            val apiResponse = decodeJson(responseJson)
            val accessToken = (apiResponse["access_token"] as? JsonPrimitive)?.content
                ?: run {
                    val errMsg = (apiResponse["error"] as? JsonPrimitive)?.contentOrNull
                        ?: (apiResponse["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                    // An explicit error = a REFUSAL (typed, non-retryable). No error at all = a shape
                    // surprise, which stays a plain Exception and stays retryable.
                    if (errMsg != null) throw DeezerAuthRejectedException(errMsg)
                    throw Exception("Login failed: no access_token in response")
                }
            session.updateCredentials(token = accessToken)

            // Get ARL
            val arlObject = callApi("user.getArl")
            val arl = (arlObject["results"] as? JsonPrimitive)?.contentOrNull
                ?: run {
                    val errMsg = (arlObject["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                    if (errMsg != null) throw DeezerAuthRejectedException(errMsg)
                    throw Exception("Login failed: no ARL in response")
                }
            session.updateCredentials(arl = arl)
        } catch (e: Exception) {
            // ⚠⚠ A REFUSAL IS DETERMINISTIC - DO NOT RETRY IT. This is independent of the
            // message work above and would be worth doing on its own. The catch used to take every
            // Exception, so a rejected password was RE-SENT THREE TIMES to a shared-account endpoint.
            // The June 2026 backoff (1.5s/3s, added because all three attempts fired within
            // milliseconds and risked Deezer rate-limiting the account) SLOWS that and does not stop
            // it - and a rate limit is exactly the outcome the backoff exists to avoid, so retrying a
            // known-bad credential makes the very risk it was added for WORSE. Two extra attempts buy
            // nothing: Deezer has already answered, and the answer will not change.
            // Transient failures (network, non-2xx, shape surprises) still retry, unchanged.
            if (e is DeezerAuthRejectedException) throw e
            if (remainingAttempts > 1) {
                delay(1500L * (4 - remainingAttempts))
                getArlByEmail(mail, password, remainingAttempts - 1)
            } else {
                throw e
            }
        }
    }

    private fun md5(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        val digest = md.digest(input.toByteArray())
        return BigInteger(1, digest).toString(16).padStart(32, '0')
    }

    private suspend fun getToken(params: Map<String, String>, sid: String): String {
        val url = "https://connect.deezer.com/oauth/user_auth.php"
        val httpUrl = url.toHttpUrlOrNull()!!.newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()

        val request = Request.Builder()
            .url(httpUrl)
            .get()
            .headers(
                Headers.headersOf(
                    "Cookie", "sid=$sid",
                    "User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/79.0.3945.130 Safari/537.36"
                )
            )
            .build()

        clientLog.newCall(request).await().use { response ->
            if (response.code == 403) throw ClientException.LoginRequired()
            // [2026-12-24] The status code only. This was "Unexpected code $response", and OkHttp's Response.toString prints the
            // address, whose query holds the email, the MD5 password and the hash: shown on screen and sent to Crashlytics.
            if (!response.isSuccessful) throw Exception("Deezer sign-in failed with status ${response.code}")
            return response.body.string()
        }
    }

    /**
     * ⚠⚠ THE TV'S LOGIN TEST, RUN ON THIS PHONE WITH NOTHING BUT [arl] (2026-10-31). Returns the account's USER_ID,
     * or null when Deezer treats the ARL as a guest (USER_ID "0" or blank) or the check fails.
     * WHY A SEPARATE TEST: makeUser's getUserData goes through callApi with the phone's WHOLE live session (arl AND
     * sid cookies, api_token), and Deezer answers for a logged-in sid even when the arl beside it is dead - so a
     * 1158 link passed that check on the phone and arrived on the TV as a guest. A paired TV has only the ARL:
     * onLogin's ARL branch sets it, getSid() fetches a fresh anonymous sid (a cookie-less user.getArl GET), then
     * getUserData. This repeats exactly that, with its own fresh sid.
     * Same shape as deezer-py's login_via_arl (RemixDev/deezer-py, deezer/__init__.py:87-110: only the arl cookie,
     * deezer.getUserData, USER_ID == 0 means not logged in; gw.py:37 sends api_token 'null' for that method).
     * ⚠️ TOUCHES NO SESSION STATE: raw requests, not callApi, which would write the response's sid into the
     * phone's session for this method. Cancellation is rethrown; every other failure is a null.
     */
    suspend fun userIdForArl(arl: String): String? = userForArl(arl)?.userId()

    private fun JsonObject.userId() = (this["USER_ID"] as? JsonPrimitive)?.contentOrNull

    // [2026-12-29] userIdForArl's requests, unchanged, giving the whole USER object: renewPipeArl saves its name and picture.
    private suspend fun userForArl(arl: String): JsonObject? = withContext(Dispatchers.IO) {
        try {
            val sidRequest = Request.Builder()
                .url("https://www.deezer.com/ajax/gw-light.php?method=user.getArl&input=3&api_version=1.0&api_token=null")
                .get()
                .build()
            val freshSid = clientLog.newCall(sidRequest).await().use { response ->
                response.headers.firstOrNull { it.second.startsWith("sid=") }
                    ?.second?.substringAfter("sid=")?.substringBefore(";")
            } ?: return@withContext null
            val url = HttpUrl.Builder()
                .scheme("https").host("www.deezer.com")
                .addPathSegments("ajax/gw-light.php")
                .addQueryParameter("method", "deezer.getUserData")
                .addQueryParameter("input", "3")
                .addQueryParameter("api_version", "1.0")
                .addQueryParameter("api_token", "null")
                .build()
            val headers = staticHeaders.newBuilder()
                .add("Cookie", "arl=${arl.sanitizeHeader()}; sid=${freshSid.sanitizeHeader()}")
                .add("Accept-Language", "$language,*")
                .add("Content-Language", language)
                .build()
            val request = Request.Builder().url(url).post("{}".toRequestBody()).headers(headers).build()
            val raw = client.newCall(request).await().use { it.body.string() }
            decodeJson(raw)["results"].objOrNull()?.get("USER").objOrNull()
                ?.takeIf { user -> user.userId().let { !it.isNullOrBlank() && it != "0" } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * ⚠⚠ A NEW GATEWAY SESSION FROM THE ARL ALONE (2026-11-01), for a session with no email/password - the linked TV,
     * or a pasted ARL. Called by callApi when Deezer answers Invalid CSRF token or NEED_USER_AUTH_REQUIRED.
     * The same two requests as userIdForArl (a cookie-less user.getArl GET for a fresh sid, then deezer.getUserData
     * with only arl + that sid and api_token "null" - deezer-py's login_via_arl, RemixDev/deezer-py,
     * deezer/__init__.py:87-110), but this one KEEPS the result: sid, checkForm token, user id and license token go
     * into the session, and the user is saved over the stored one through DeezerSession.onUserRenewed, so the next
     * cold start does not restore the stale pair. Raw requests, not callApi, so a failure here cannot re-enter
     * callApi's error branches.
     * RETURNS: true = renewed (or another call already renewed while this one waited on [arlRenewal]); false = Deezer
     * served the ARL as a GUEST (USER_ID "0" or blank, see hasUserId) - the one answer that means the ARL is dead.
     * THROWS on anything else (network, HTTP status, no USER object, no checkForm): not a verdict on the ARL, so
     * nothing is latched and the next call tries again. That split is what keeps this off the 1108 / September
     * credentialsRejected path: only an explicit guest answer latches, and setLoginUser clears it on the next login.
     */
    /**
     * [2026-11-11] THE SILENT RE-LOGIN WITH THE STORED EMAIL AND PASSWORD, for callApi's NEED_USER_AUTH_REQUIRED answer. The same
     * steps as callApi's "Invalid CSRF token" branch: onLogin("userPass") (getArlByEmail, then makeUser), setLoginUser, and the
     * renewed user saved over the stored one (DeezerSession.onUserRenewed).
     * SINGLE-FLIGHT on [passwordRelogin]: concurrent calls refused at once share one re-login. A caller that waited finds the
     * token changed under it and just retries; one that finds the refusal latch set throws without asking Deezer again.
     * [CORRECTED 2026-12-29] For callApi's "Invalid CSRF token" answer too, and no longer those steps: the sign-in is [sharedSignIn]'s, in a
     * session of its own, so the login in use stays whole until the new one replaces it. setLoginUser is not called from here any more.
     * OUTCOMES: returns when the session is renewed. Deezer refusing the credentials (DeezerAuthRejectedException) latches
     * credentialsRejected and isArlExpired and throws LoginRequired, as the CSRF branch does. Anything else propagates
     * unchanged and latches nothing, so the next call tries again: a 403 from connect.deezer.com is LoginRequired as before
     * (getToken), a network failure stays a network failure.
     */
    private suspend fun reloginWithStoredPassword(sent: DeezerCredentials, reason: String, method: String) {
        try {
            sharedSignIn(reason, method) { it.token.isEmpty() || it.token == sent.token }
        } catch (e: DeezerAuthRejectedException) {
            // ⚠⚠ A WEB LOGIN'S PASSWORD IS UNVERIFIED, SO ITS REFUSAL GETS ONE ARL RENEWAL BEFORE THE LATCH (2026-11-11).
            // webViewRequest.onStop stores the PASSWORD field of Deezer's own deezer_userAuth request, and nothing shows whether
            // the page sends it plain, as getArlByEmail needs (it MD5s it), or already hashed - the one public client that reads
            // the field (upstream LuftVerbot/echo-deezer-extension) treats it as plain without saying why. A hashed one would be
            // refused here every time. The ARL the web page set is still valid in that case, so the Nov 1 path renews from it
            // (renewSessionFromArl) and the session carries on, unlatched. The password stays stored either way, because TV
            // linking sends it so the TV gets its own login (TvPairingFragment): dropping it brought back the shared-ARL TV
            // failures of Nov 1-2. Email/password FORM logins (no marker) latch exactly as before.
            // The token passed is the CURRENT one, not this call's: a refusal after getArlByEmail's token step has already
            // replaced it, and renewSessionFromArl would read that as "another call renewed" and skip the renewal.
            // [CORRECTED 2026-12-29] This call's: a refused sign-in no longer touches the login in use, so a changed token does mean that.
            if (session.loginSource == DeezerSession.LOGIN_SOURCE_WEB &&
                renewSessionFromArl(sent.token)
            ) return
            // [2026-12-29] Never for a login still being tried: the login from before is put back, and it was not refused.
            if (e.duringTry) throw ClientException.LoginRequired()
            session.isArlExpired(true)
            session.setCredentialsRejected(true)
            throw ClientException.LoginRequired()
        }
    }

    /**
     * [2026-12-29] ONE SILENT SIGN-IN FOR EVERY REQUEST THAT NEEDS ONE: callApi's two answers and the ARL renewal for lyrics and mixes. The
     * first starts it, the rest wait for the same one, and none starts when [isStale] says the login was already replaced.
     * TIME LIMIT: [SIGN_IN_MS], then everyone waiting gets a timeout, which the app treats as a network failure. That, or any other
     * network failure, says nothing about the password: nothing is latched, and the next request may start a new one.
     * Throws DeezerAuthRejectedException only when Deezer refused the email and password still stored. What that means is the caller's to decide.
     */
    private suspend fun sharedSignIn(reason: String, method: String, isStale: (DeezerCredentials) -> Boolean) {
        val running = passwordRelogin.withLock {
            val current = session.credentials
            if (!isStale(current)) return
            if (session.credentialsRejected) throw ClientException.LoginRequired()
            signIn?.takeIf { it.isActive } ?: signInScope.async {
                // [2026-12-29] TEMPORARY, approved by the user: what makes the Moto sign in again and again (1219). Remove once read, with
                // DeezerCredentials.tokenSid. sidChanged=true: we paired one session's sid with another's token. false, and a different
                // method each time: Deezer ended the session. false, and the same method each time: Deezer refuses that method.
                println("GladixDeezer SIGN-IN reason=$reason method=$method sidChanged=${current.sid != current.tokenSid}")
                runCatching { withTimeoutOrNull(signInMs) { signInApart(current) } ?: throw signInTimeout() }
            }.also { signIn = it }
        }
        running.await().getOrThrow()
    }

    private fun signInTimeout() = SocketTimeoutException("Deezer sign-in took too long")

    // The login's source in a user's extras (DeezerSession.loginSource), so a renewal saved over the stored user keeps it.
    private fun loginSourceExtra(): Map<String, String> =
        session.loginSource.takeIf { it.isNotEmpty() }?.let { mapOf(DeezerSession.LOGIN_SOURCE_KEY to it) }.orEmpty()

    // [2026-12-29] With sharedSignIn's time limit, the wait for a renewal already running included: the requests waited one after another,
    // each for its own attempt, when Deezer did not answer. A timeout latches nothing, like any other failure here.
    private suspend fun renewSessionFromArl(staleToken: String): Boolean =
        withTimeoutOrNull(signInMs) { renewFromArl(staleToken) } ?: throw signInTimeout()

    private suspend fun renewFromArl(staleToken: String): Boolean = arlRenewal.withLock {
        val current = session.credentials
        if (current.token.isNotEmpty() && current.token != staleToken) return@withLock true
        val arl = current.arl.takeIf { it.isNotEmpty() } ?: return@withLock false
        val sidRequest = Request.Builder()
            .url("https://www.deezer.com/ajax/gw-light.php?method=user.getArl&input=3&api_version=1.0&api_token=null")
            .get()
            .build()
        val freshSid = clientLog.newCall(sidRequest).await().use { response ->
            response.headers.firstOrNull { it.second.startsWith("sid=") }
                ?.second?.substringAfter("sid=")?.substringBefore(";")
        } ?: throw Exception("Deezer session renewal: no sid issued")
        val url = HttpUrl.Builder()
            .scheme("https").host("www.deezer.com")
            .addPathSegments("ajax/gw-light.php")
            .addQueryParameter("method", "deezer.getUserData")
            .addQueryParameter("input", "3")
            .addQueryParameter("api_version", "1.0")
            .addQueryParameter("api_token", "null")
            .build()
        val headers = staticHeaders.newBuilder()
            .add("Cookie", "arl=${arl.sanitizeHeader()}; sid=${freshSid.sanitizeHeader()}")
            .add("Accept-Language", "$language,*")
            .add("Content-Language", language)
            .build()
        val request = Request.Builder().url(url).post("{}".toRequestBody()).headers(headers).build()
        val (body, setSid) = client.newCall(request).await().use { response ->
            if (!response.isSuccessful) throw Exception("Deezer session renewal failed with status ${response.code}")
            val sidCookie = response.headers.firstOrNull { it.second.startsWith("sid=") }
                ?.second?.substringAfter("sid=")?.substringBefore(";")
            response.body.string() to sidCookie
        }
        val results = decodeJson(body)["results"].objOrNull()
            ?: throw Exception("Deezer session renewal: no results in getUserData")
        val user = results["USER"].objOrNull()
            ?: throw Exception("Deezer session renewal: no USER in getUserData")
        val userId = (user["USER_ID"] as? JsonPrimitive)?.contentOrNull
        if (userId.isNullOrBlank() || userId == "0") {
            // [2026-12-29] The callers mark the ARL as dead on false. Not for one still being tried on the sign-in screen (DeezerSession.startTry).
            if (current.signInTry != null) throw ClientException.LoginRequired()
            return@withLock false
        }
        val token = (results["checkForm"] as? JsonPrimitive)?.contentOrNull
            ?: throw Exception("Deezer session renewal: no checkForm token")
        val licenseToken = (user["OPTIONS"] as? JsonObject)
            ?.get("license_token")?.let { (it as? JsonPrimitive)?.contentOrNull } ?: ""
        val sid = setSid ?: freshSid
        // [2026-12-29] Only over the account it was for: written unconditionally, a renewal ending after a sign-out put its values back.
        if (!session.renewFor(current) { it.copy(sid = sid, token = token, userId = userId, licenseToken = licenseToken) }) return@withLock true
        session.isArlExpired(false)
        // Same fields as makeUser builds, so the stored user keeps its name and picture.
        val name = (user["BLOG_NAME"] as? JsonPrimitive)?.contentOrNull ?: ""
        val cover = (user["USER_PICTURE"] as? JsonPrimitive)?.contentOrNull ?: ""
        session.notifyUserRenewed(
            User(
                id = userId,
                name = name,
                cover = "https://cdn-images.dzcdn.net/images/user/$cover/100x100-000000-80-0-0.jpg".toImageHolder(),
                extras = mapOf(
                    "arl" to arl,
                    "user_id" to userId,
                    "sid" to sid,
                    "token" to token,
                    "license_token" to licenseToken,
                    "email" to current.email,
                    "pass" to current.pass
                ) + loginSourceExtra()
            )
        )
        true
    }

    suspend fun getSid() {
        val url = "https://www.deezer.com/ajax/gw-light.php?method=user.getArl&input=3&api_version=1.0&api_token=null"
        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        // [2026-12-23] Closed: only the headers are read, so the unread body used to hold its connection.
        clientLog.newCall(request).await().use { response ->
            response.headers.forEach {
                if (it.second.startsWith("sid=")) {
                    session.updateCredentials(sid = it.second.substringAfter("sid=").substringBefore(";"))
                }
            }
        }
    }

    //<============= Media =============>

    private val deezerMedia by lazy { DeezerMedia(this, session, clientNP) }

    suspend fun getMP3MediaUrl(track: Track, is128: Boolean): JsonObject = deezerMedia.getMP3MediaUrl(track, arl, sid, licenseToken, is128)

    suspend fun getMediaUrl(track: Track, quality: String): JsonObject = deezerMedia.getMediaUrl(track, quality)

    //<============= Search =============>

    private val deezerSearch by lazy { DeezerSearch(this) }

    suspend fun search(query: String): JsonObject = deezerSearch.search(query)

    suspend fun searchSuggestions(query: String): JsonObject = deezerSearch.searchSuggestions(query)

    suspend fun setSearchHistory(query: String) = deezerSearch.setSearchHistory(query)

    suspend fun getSearchHistory(): JsonObject = deezerSearch.getSearchHistory()

    suspend fun deleteSearchHistory() = deezerSearch.deleteSearchHistory(userId)

    //<============= Tracks =============>

    private val deezerTrack by lazy { DeezerTrack(this) }

    suspend fun track(id: String): JsonObject = deezerTrack.track(id)

    suspend fun getListData(ids: List<String>): List<JsonObject> = deezerTrack.getListData(ids)

    // [2026-12-05] One page of the liked list (was the whole list at nb=10000); see DeezerTrack.getTracks.
    suspend fun getTracks(start: Int, nb: Int): JsonObject = deezerTrack.getTracks(userId, start, nb)

    // [2026-12-05] One page of the liked song ids, with the list's checksum; see DeezerTrack.getFavoriteIds.
    suspend fun getFavoriteIds(start: Int, nb: Int, checksum: String?): JsonObject =
        deezerTrack.getFavoriteIds(start, nb, checksum)

    suspend fun addFavoriteTrack(id: String) = deezerTrack.addFavoriteTrack(id)

    suspend fun removeFavoriteTrack(id: String) = deezerTrack.removeFavoriteTrack(id)

    //<============= Artists =============>

    private val deezerArtist by lazy { DeezerArtist(this) }

    suspend fun artist(id: String): JsonObject = deezerArtist.artist(id)

    suspend fun getArtists(): JsonObject = deezerArtist.getArtists(userId)

    suspend fun followArtist(id: String) = deezerArtist.followArtist(id)

    suspend fun unfollowArtist(id: String) = deezerArtist.unfollowArtist(id)

    suspend fun artistAlbums(id: String, start: Int): JsonObject = deezerArtist.artistAlbums(id, start)

    //<============= Albums =============>

    private val deezerAlbum by lazy { DeezerAlbum(this) }

    suspend fun album(album: Album): JsonObject = deezerAlbum.album(album)

    suspend fun getAlbums(): JsonObject = deezerAlbum.getAlbums(userId)

    suspend fun addFavoriteAlbum(id: String) = deezerAlbum.addFavoriteAlbum(id)

    suspend fun removeFavoriteAlbum(id: String) = deezerAlbum.removeFavoriteAlbum(id)

    //<============= Shows =============>

    private val deezerShow by lazy { DeezerShow(this) }

    suspend fun show(album: Album): JsonObject = deezerShow.show(album, language, userId)

    suspend fun getShows(): JsonObject = deezerShow.getShows(userId)

    suspend fun addFavoriteShow(id: String) = deezerShow.addFavoriteShow(id)

    suspend fun removeFavoriteShow(id: String) = deezerShow.removeFavoriteShow(id)

    suspend fun getEpisode(id: String): JsonObject = deezerShow.getEpisode(id)

    suspend fun bookmarkEpisode(id: String, offset: Long, duration: Double) = deezerShow.bookmarkEpisode(id, offset, duration)

    //<============= Playlists =============>

    private val deezerPlaylist by lazy { DeezerPlaylist(this) }

    suspend fun playlist(playlist: Playlist): JsonObject = deezerPlaylist.playlist(playlist)

    // [2026-12-05] Header only (no songs), for DeezerPlaylistClient.loadPlaylist; see DeezerPlaylist.playlistHeader.
    suspend fun playlistHeader(playlist: Playlist): JsonObject = deezerPlaylist.playlistHeader(playlist)

    // [2026-12-05] One page; see DeezerPlaylist.getSongs.
    suspend fun playlistSongs(playlist: Playlist, start: Int, nb: Int): JsonObject =
        deezerPlaylist.getSongs(playlist, start, nb)

    suspend fun getPlaylists(): JsonObject = deezerPlaylist.getPlaylists(userId)

    suspend fun addFavoritePlaylist(id: String) = deezerPlaylist.addFavoritePlaylist(id)

    suspend fun removeFavoritePlaylist(id: String) = deezerPlaylist.removeFavoritePlaylist(id)

    suspend fun addToPlaylist(playlist: Playlist, tracks: List<Track>) = deezerPlaylist.addToPlaylist(playlist, tracks)

    suspend fun removeFromPlaylist(playlist: Playlist, tracks: List<Track>, indexes: List<Int>) = deezerPlaylist.removeFromPlaylist(playlist, tracks, indexes)

    suspend fun createPlaylist(title: String, description: String? = ""): JsonObject = deezerPlaylist.createPlaylist(title,description)

    suspend fun deletePlaylist(id: String) = deezerPlaylist.deletePlaylist(id)

    suspend fun updatePlaylist(id: String, title: String, description: String? = "") = deezerPlaylist.updatePlaylist(id, title, description)

    suspend fun updatePlaylistOrder(playlistId: String, ids: MutableList<String>) = deezerPlaylist.updatePlaylistOrder(playlistId, ids)

    //<============= Radios =============>

    private val deezerRadio by lazy { DeezerRadio(this) }

    suspend fun mix(id: String): JsonObject = deezerRadio.mix(id)

    suspend fun mixArtist(id: String): JsonObject = deezerRadio.mixArtist(id)

    suspend fun radio(trackId: String, artistId: String): JsonObject = deezerRadio.radio(trackId, artistId)

    suspend fun flow(id: String): JsonObject = deezerRadio.flow(id, userId)

    //<============= Pages =============>

    suspend fun page(page: String): JsonObject {
        return callApi(
            method = "page.get",
            gatewayInput = """
                {"PAGE":"$page","VERSION":"2.5","SUPPORT":{"ads":[],"deeplink-list":["deeplink"],"event-card":["live-event"],"grid-preview-one":["album","artist","artistLineUp","channel","livestream","flow","playlist","radio","show","smarttracklist","track","user","video-link","external-link"],"grid-preview-two":["album","artist","artistLineUp","channel","livestream","flow","playlist","radio","show","smarttracklist","track","user","video-link","external-link"],"grid":["album","artist","artistLineUp","channel","livestream","flow","playlist","radio","show","smarttracklist","track","user","video-link","external-link"],"horizontal-grid":["album","artist","artistLineUp","channel","livestream","flow","playlist","radio","show","smarttracklist","track","user","video-link","external-link"],"horizontal-list":["track","song"],"item-highlight":["radio"],"large-card":["album","external-link","playlist","show","video-link"],"list":["episode"],"mini-banner":["external-link"],"slideshow":["album","artist","channel","external-link","flow","livestream","playlist","show","smarttracklist","user","video-link"],"small-horizontal-grid":["flow"],"long-card-horizontal-grid":["album","artist","artistLineUp","channel","livestream","flow","playlist","radio","show","smarttracklist","track","user","video-link","external-link"],"filterable-grid":["flow"]},"LANG":"$langCode","OPTIONS":["deeplink_newsandentertainment","deeplink_subscribeoffer"]}
            """.trimIndent()
        )
    }

    //<============= Lyrics =============>

    /**
     * Track ids for one smarttracklist, over GRAPHQL. NOT the gateway — page.get has no smarttracklist
     * page type ("Page type smarttracklist does not exist", measured 2026-09-07), which is why this looks
     * nothing like its neighbours.
     *
     * QUERY VERIFIED FROM OPEN SOURCE, not from traffic capture: music-assistant/deezer-python-gql,
     * queries/get_smart_tracklist.graphql — variables $smartTracklistId: String!, $first: Int = 50,
     * $after: String; tracks at data.smartTracklist.tracks.edges[].node, confirmed twice (the .graphql
     * document and the generated model deezer_python_gql/generated/get_smart_tracklist.py, whose aliases
     * are "smartTracklist" and "pageInfo"). Fragments are inlined to the ONE field we consume.
     *
     * ⚠️ WE ASK FOR `node { id }` AND NOTHING ELSE, DELIBERATELY. TrackFields carries no MD5_ORIGIN, no
     * FILESIZE_* and no TRACK_TOKEN, so a Track built from it renders correctly and CANNOT PLAY. The ids
     * go to song.getListData and the existing DeezerParser.toTrack does the rest — see the block note on
     * DeezerPlaylistClient.smartTracklistTracks before changing this selection set.
     *
     * WHICH ID: the SLOT form (data.SMARTTRACKLIST_ID, e.g. "inspired-by-1"), NOT the compound instance id
     * (data.ID). Measured 2026-09-07 — `me { madeForMe }` returned
     * [6563868601, inspired-by-1 … inspired-by-5, new-releases], so the API addresses these by slot and
     * DeezerParser.toSmartTracklist already stores the right one. The leading bare-numeric id is the Flow
     * node (the user id), a different type in the same union; it is not handled here.
     *
     * ⚠️ [CORRECTED 2026-10-09] THIS USED TO READ "JWT PER CALL, NOT CACHED … If a second pipe
     * consumer appears, factor a cached holder THEN. Mirrors `lyrics` below." BOTH HALVES ARE NOW DONE,
     * not wrong: pipe track search became the third consumer, so the holder exists and the handshake is
     * factored out. The exchange, the cache and the "second auth surface" exposure note all live at
     * [pipeGraphQl] now; its reasoning quotes this note's measured ~6-minute TTL, which is still the
     * number that constrains the fallback TTL. Nothing about the SELECTION SET below changed.
     * [2026-12-29] Patient, as [lyrics] (PipeTokens): a mix is never saved (it carries an expiry, Cached.carriesExpiry), so a refused
     * token left the page with only "Deezer refused this request."; "Invalid Arl provided" was first seen here, in September.
     * [fromCar]: asked once, and what else is done runs in the background (PipeTokens.get, inBackground).
     */
    suspend fun smartTracklistTrackIds(id: String, fromCar: Boolean = false, first: Int = 100): List<String> {
        val params = encodeJson {
            put("operationName", "GetSmartTracklist")
            put("query", $$"query GetSmartTracklist($smartTracklistId: String!, $first: Int = 50) { smartTracklist(smartTracklistId: $smartTracklistId) { id tracks(first: $first) { edges { node { id } } } } }")
            putJsonObject("variables") {
                put("smartTracklistId", id)
                put("first", first)
            }
        }
        val body = pipeGraphQl(params, patient = !fromCar, inBackground = fromCar)
        // GraphQL reports failures in a top-level `errors` array with HTTP 200 and a null data field — the
        // same shape of trap as the gateway's `error` key, so it is read rather than left to surface as an
        // empty list. Same house rule as callApi's GATEWAY-ERROR line: a refusal must not look like "none".
        body["errors"]?.let {
            println("GladixDeezer STL-GQL id=$id errors=${it.toString().take(300)}")
        }
        val edges = body["data"]?.jsonObject?.get("smartTracklist")?.jsonObject
            ?.get("tracks")?.jsonObject?.get("edges") as? JsonArray
        return edges?.filterIsInstance<JsonObject>()
            ?.mapNotNull { (it["node"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull }
            .orEmpty()
    }

    /**
     * [2026-12-30] The finished covers of the mixes on Home: see MixCovers. The size is Image Quality's, at most 1500: the signature
     * covers the size, so it has to be asked for here. Never patient (PipeTokens): a refused token costs the covers and renews nothing.
     */
    internal val mixCovers by lazy {
        MixCovers(pipeScope, { session.credentials.userId }) {
            val size = (session.settings?.getInt("image_quality") ?: 480).coerceAtMost(1500)
            val urls = "urls(pictureRequest: { width: $size, height: $size })"
            pipeGraphQl(encodeJson {
                put("operationName", "MixCovers")
                put("query", "query MixCovers { me { madeForMe(first: 20) { edges { node { ... on SmartTracklist { " +
                    "id cover { $urls } mosaicCover { $urls } } } } } } }")
            })
        }
    }

    // [2026-12-28] The one patient caller (PipeTokens): the others fall back without a word or run inside a time limit. [byUser]: Refresh.
    // [CORRECTED 2026-12-29] Not the only one: smartTracklistTrackIds (Made for You mixes) had no fallback either, and is patient too now.
    suspend fun lyrics(id: String, byUser: Boolean = false): JsonObject {
        // ⚠️ SECOND AUTH SURFACE - pipe is NOT the gateway's ARL/sid path, so this can fail while
        // the rest of Deezer works. Full note at pipeGraphQl, which now owns the handshake for all three
        // consumers; the observed failure was transient and surface-specific.
        val params = encodeJson {
            put("operationName", "SynchronizedTrackLyrics")
            put("query", $$"query SynchronizedTrackLyrics($trackId: String!) {\n  track(trackId: $trackId) {\n    id\n    isExplicit\n    lyrics {\n      id\n      copyright\n      text\n      writers\n      synchronizedLines {\n        lrcTimestamp\n        line\n        milliseconds\n        duration\n        __typename\n      }\n      __typename\n    }\n    __typename\n  }\n}")
            putJsonObject("variables") {
                put("trackId", id)
            }
        }
        return pipeGraphQl(params, patient = true, byUser = byUser)
    }

    /**
     * Track search over pipe GraphQL, returned as GATEWAY-SHAPED song records.
     *
     * ⚠⚠ WHY THIS RETURNS SYNTHESISED GATEWAY JSON INSTEAD OF `Track`s. Its one consumer splices
     * the result into pageSearch's `results["TRACK"]["data"]` before tabs and shelves are built, which is
     * the ONLY point both the "All" shelf list and the TRACK tab read - one change, no parser edits, and
     * DeezerParser.toEchoMediaItem/toTrack keep working untouched. Returning `Track`s would mean teaching
     * two separate consumers about a second representation. Measured 2026-10-09: pipe returns the tracks
     * the gateway's search index does not - the catalogue was re-issued under new ids (the acoustic single
     * is 3913168001 on pipe, 1987857917 in the gateway's own album listing) - while gateway ALBUM, ARTIST
     * and PLAYLIST were as good or better, which is why ONLY the TRACK section is replaced.
     * [CORRECTED 2026-11-07] And only when the gateway's TRACK section is empty (DeezerSearchClient.withPipeTracks, GitHub #5).
     *
     * ⚠️ NO TRACK_TOKEN, DELIBERATELY, AND IT IS WHAT MAKES THESE PLAYABLE. Pipe carries no
     * TRACK_TOKEN / MD5_ORIGIN / FILESIZE_*, so DeezerTrackClient.loadTrack's empty-token self-heal fires,
     * re-fetches by id and merges the gateway's extras onto this track's display fields. Verified
     * 2026-10-09 that deezer.pageTrack resolves the new ids WITH a token - without that this whole path
     * would render correctly and refuse to play. Same split as smartTracklistTrackIds: pipe for identity,
     * gateway for playback. DO NOT add a token field here.
     * [CORRECTED 2026-11-07] Playability no longer depends on that refetch: the relay rungs send the id alone, and the
     * 128/mp3 rung check (createStreamableForQuality) fetches a missing token itself. The refetch stays for these
     * rows, for the cover pipe may not carry: DeezerTrackClient.loadTrack skips it only for a row with a TRACK_TOKEN_EXPIRE,
     * which these never have.
     *
     * ⚠️ NO `VERSION` KEY. Pipe's `title` already contains the version marker ("… (Acoustic)"), and
     * toTrack APPENDS VERSION to the title - setting both would double the suffix.
     * ⚠️ NO ARTIST PICTURES. parseArtists reads ART_PICTURE per artist and pipe's contributors
     * carry none, so artist thumbnails are absent on these rows. Accepted: search rows show the TRACK
     * cover, which is present.
     * ⚠️ ALB_PICTURE ONLY WHEN `cover.id` IS A 32-HEX MD5. getCover builds
     * cdn-images.dzcdn.net/images/cover/<md5>/… from a HASH, not a URL, and it is unverified whether
     * pipe's cover.id is that same md5. The guard means a non-md5 yields NO cover rather than a broken
     * image - and a Tracks tab with missing covers is then the signal that it is not an md5, which is the
     * measurement. Do not strip the check without making that measurement first.
     *
     * ⚠️ NO `media { rights … }` IN THE SELECTION, AND IT IS NOT AN OVERSIGHT. Availability was
     * selected during the 2026-10-09 measurement and is the field that produced TrackMediaNotFoundException
     * on an "Other Worlds" search. We do not need it - nothing here filters on availability, deliberately:
     * the 2026-09-12 FILESIZE investigation measured 12/12 against "unplayable" tracks and was refuted two
     * captures later, so emptiness is not evidence a track cannot play. Adding it back buys a field nobody
     * reads and a per-node failure mode.
     *
     * Returns null ONLY when no rows map, so the caller keeps the gateway's own TRACK section then.
     * A non-empty `errors[]` alongside usable rows is logged and otherwise ignored - see the body.
     */
    suspend fun searchTracksPipe(query: String, first: Int = PIPE_SEARCH_TRACKS): JsonArray? {
        val params = encodeJson {
            put("operationName", "Search")
            put("query", $$"query Search($query: String!, $tracksFirst: Int!) { search(query: $query) { results { tracks(first: $tracksFirst) { edges { node { id title duration isExplicit ISRC album { id displayTitle cover { id urls(pictureRequest: { width: 500, height: 500 }) } } contributors(first: 3, roles: [MAIN, FEATURED]) { edges { node { ... on Artist { id name } } } } } } } } } }")
            putJsonObject("variables") {
                put("query", query)
                put("tracksFirst", first)
            }
        }
        val body = pipeGraphQl(params)
        // Lenient at every hop, which is the existing intent - the `as? JsonArray` at the end was
        // already type-safe while the hops above it were not. Partial GraphQL errors are normal
        // here (see the note below), so a missing branch means "no rows", never a throw.
        val edges = body["data"].objOrNull()?.get("search").objOrNull()
            ?.get("results").objOrNull()?.get("tracks").objOrNull()
            ?.get("edges") as? JsonArray
        // ⚠⚠ PARTIAL ERRORS ARE NORMAL HERE AND MUST NOT DISCARD THE ROWS. GraphQL answers HTTP
        // 200 with BOTH a populated `data` and a non-empty `errors[]` when one field of one node fails to
        // resolve. Measured 2026-10-09: an "Other Worlds" search returned good track edges alongside a
        // TrackMediaNotFoundException. An earlier version of this function returned null on ANY `errors`
        // entry, which would have silently dropped pipe for exactly those queries and fallen back to the
        // gateway's empty TRACK section - the defect this whole path exists to fix, re-created by its own
        // error handling. So errors are LOGGED, never fatal; the only fatal condition is "no rows mapped".
        // ⚠️ THE LOG IS NOT OPTIONAL, because silence from this function is otherwise ambiguous: a
        // TOTAL refusal (null data + errors) and an honestly empty result both leave by the same
        // `songs.isEmpty()` return below. `partial=` is what separates them - true means data survived
        // alongside an error, false means the refusal was total. Same house rule as callApi's
        // GATEWAY-ERROR line: a refusal must never read as "none".
        body["errors"]?.let {
            println(
                "GladixDeezer SEARCH-GQL partial=${edges != null} " +
                    "errors=${it.toString().take(300)}"
            )
        }
        if (edges == null) return null
        val songs = edges.filterIsInstance<JsonObject>()
            .mapNotNull { (it["node"] as? JsonObject)?.let(::pipeNodeToSong) }
        return if (songs.isEmpty()) null else buildJsonArray { songs.forEach { add(it) } }
    }

    /**
     * [2026-12-24] The artists behind an artist page's Related Artists row, 20 at most, as the public list gave. Same artists in the
     * same order as api.deezer.com/artist/{id}/related for 4 of 5 artists compared with a guest session; Deezer's schema says it
     * can vary by user and country. Throws when the reply has no list, so a failure is never read as "none";
     * DeezerArtistClient then shows the row's own artists.
     */
    suspend fun relatedArtists(id: String): List<JsonObject> {
        val body = pipeGraphQl(encodeJson {
            put("operationName", "RelatedArtists")
            put("query", $$"query RelatedArtists($id: String!) { artist(artistId: $id) { relatedArtist(first: 20) { edges { node { id name fansCount picture { urls(pictureRequest: { width: 500, height: 500 }) } } } } } }")
            putJsonObject("variables") { put("id", id) }
        })
        return body["data"].objOrNull()?.get("artist").objOrNull()?.get("relatedArtist").objOrNull()
            ?.get("edges").requireArr("artist.relatedArtist.edges")
            .mapNotNull { edge -> edge.objOrNull()?.get("node").objOrNull() }
    }

    /**
     * [2026-12-24] Where the user stopped in each podcast episode, episode id to seconds, for DeezerParser.toEpisode. Was
     * episode.bookmarkGetList on api.deezer.com, which Deezer may close (see the note at getArlByEmail). Saving a position is
     * unchanged (DeezerShow.bookmarkEpisode, on www.deezer.com).
     * NEVER THROWS except on cancellation: a failure or EPISODE_POSITIONS_TIMEOUT_MS returns what has arrived, usually nothing, and
     * the episodes show without positions.
     * Paging and the unit (seconds) are read from music-assistant/server, providers/deezer/helpers.py fetch_all_bookmarks. Deezer
     * accepted this query's fields on 2026-12-24 but answers a guest with UnloggedUserError: not tested with an account.
     */
    suspend fun episodePositions(): Map<String?, Long?> {
        val positions = mutableMapOf<String?, Long?>()
        try {
            withTimeoutOrNull(EPISODE_POSITIONS_TIMEOUT_MS) {
                var after: String? = null
                do {
                    val asked = after
                    val page = pipeGraphQl(encodeJson {
                        put("operationName", "EpisodePositions")
                        put("query", $$"query EpisodePositions($first: Int!, $after: String) { me { podcastEpisodeBookmarks(first: $first, after: $after) { edges { node { position episode { id } } } pageInfo { hasNextPage endCursor } } } }")
                        putJsonObject("variables") {
                            put("first", 50)
                            put("after", asked)
                        }
                    })["data"].objOrNull()?.get("me").objOrNull()?.get("podcastEpisodeBookmarks").objOrNull()
                    page?.get("edges").arrOrNull().orEmpty().forEach { edge ->
                        val node = edge.objOrNull()?.get("node").objOrNull()
                        val id = (node?.get("episode").objOrNull()?.get("id") as? JsonPrimitive)?.contentOrNull
                        val seconds = (node?.get("position") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong()
                        if (id != null && seconds != null) positions[id] = seconds
                    }
                    val info = page?.get("pageInfo").objOrNull()
                    after = (info?.get("endCursor") as? JsonPrimitive)?.contentOrNull
                        ?.takeIf { (info["hasNextPage"] as? JsonPrimitive)?.contentOrNull == "true" && it != asked }
                } while (after != null)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return positions
    }

    private fun pipeNodeToSong(node: JsonObject): JsonObject? {
        fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
        val id = node.s("id")?.takeIf { it.isNotBlank() } ?: return null
        val title = node.s("title") ?: return null
        val album = node["album"] as? JsonObject
        val cover = album?.get("cover") as? JsonObject
        // ⚠⚠ [CORRECTED 2026-10-09] cover.id IS NOT THE MD5 - MEASURED ON DEVICE, NOT INFERRED.
        // This read `cover.s("id")` and gated it on a 32-hex check, with a note saying a missing cover
        // would be the signal if that guess was wrong. It was wrong, and the signal arrived exactly as
        // described: Pipe rows had no thumbnail in search and no art in the player. The note's own
        // instruction was "do not strip the check without making that measurement first" - the
        // measurement is now made, and the check STAYS; only the source of the md5 changes.
        // ⚠️ THE MD5 COMES OUT OF THE URL, WHICH IS WHY NO SCHEMA FIELD WAS NEEDED. `urls` renders
        // https://cdn-images.dzcdn.net/images/cover/<md5>/500x500-000000-80-0-0.jpg - the same shape
        // DeezerParser.getCover builds - so the hash is the path segment after "/images/cover/". The repo's
        // own queries select only `id` and `urls` on that type and its schema excerpt does not reach the
        // Picture definition, so there is no documented hash field to prefer over this.
        // ⚠️ BOTH SHAPES HANDLED because the arity of `urls` is not established here: a JsonArray
        // (take the first entry) or a bare primitive. Guessing one and being wrong is how this field
        // produced a silent null the first time.
        val coverUrl = cover?.get("urls").let { urls ->
            when (urls) {
                is JsonArray -> (urls.firstOrNull() as? JsonPrimitive)?.contentOrNull
                is JsonPrimitive -> urls.contentOrNull
                else -> null
            }
        }
        val coverId = coverUrl
            ?.substringAfter("/images/cover/", "")
            ?.substringBefore('/')
            ?.takeIf { it.isNotEmpty() }
            ?: cover?.s("id")
        val artists = ((node["contributors"] as? JsonObject)?.get("edges") as? JsonArray)
            ?.filterIsInstance<JsonObject>()
            ?.mapNotNull { it["node"] as? JsonObject }
            .orEmpty()
        return buildJsonObject {
            put("__TYPE__", "song")
            put("SNG_ID", id)
            put("SNG_TITLE", title)
            node.s("duration")?.let { put("DURATION", it) }
            put("EXPLICIT_LYRICS", if (node.s("isExplicit") == "true") "1" else "0")
            node.s("ISRC")?.let { put("ISRC", it) }
            album?.s("id")?.let { put("ALB_ID", it) }
            album?.s("displayTitle")?.let { put("ALB_TITLE", it) }
            if (coverId != null && COVER_MD5.matches(coverId)) put("ALB_PICTURE", coverId)
            putJsonArray("ARTISTS") {
                artists.forEach { artist ->
                    addJsonObject {
                        put("ART_ID", artist.s("id").orEmpty())
                        put("ART_NAME", artist.s("name").orEmpty())
                    }
                }
            }
        }
    }

    // ⚠⚠ THE SINGLE PIPE AUTH + TRANSPORT. FACTORED OUT 2026-10-09 BECAUSE THE CODE SAID TO.
    // The note that used to sit inside smartTracklistTrackIds read: "THE HANDSHAKE IS DUPLICATED INLINE
    // in this function and in lyrics, so both carry this exposure. If a third consumer appears, factor
    // the exchange out THEN." Pipe track search is that third consumer, so this is that moment, and the
    // exposure note moves here with it:
    // ⚠️ THIS IS A SECOND AUTH SURFACE, NOT THE GATEWAY'S. ARL + sid are POSTed to
    // auth.deezer.com/login/arl for a JWT used as `Authorization: Bearer` on pipe.deezer.com; callApi
    // never touches that JWT and sends the ARL/sid cookie straight to gw-light.php. SO ONE CAN REFUSE
    // WHILE THE OTHER WORKS, AND THAT IS NOT A CONTRADICTION - measured (Crashlytics, 2026-09-12): this
    // handshake returned `"Invalid Arl provided"` while the gateway kept serving tracks, playlists and
    // search on the same ARL, and it recovered on its own. DO NOT READ A PIPE AUTH FAILURE AS EVIDENCE
    // THAT THE ARL IS BAD - check the gateway before concluding anything.
    //
    // ⚠⚠ [CORRECTED 2026-10-09] THE OLD DECISION WAS "JWT PER CALL, NOT CACHED", AND ITS
    // REASONING IS WHY THE CACHE LOOKS LIKE THIS RATHER THAN BEING DROPPED IN NAIVELY. That note said:
    // the token's TTL is ~6 minutes, a cache needs expiry tracking AND a 401-refresh path, the 401 path
    // has to exist either way, and one extra round trip is invisible when opening a mix. All still true.
    // What changed is the THIRD consumer: AndroidAutoCallback.performSearch wraps a whole search in
    // withTimeout(10_000) covering extension init and a page load, so a cold auth leg per query is how a
    // working AA search becomes an empty one. The note's own release condition - "if a second pipe
    // consumer appears, factor a cached holder THEN" - is met.
    // ⚠️ AND ITS MEASURED NUMBER IS LOAD-BEARING: ~6 MINUTES. A fallback TTL must stay well under
    // that or we would cache a token past its life, which is worse than not caching. Hence 90s, and a
    // 30s margin rather than a larger one - 60s would spend a sixth of a 6-minute token.
    // ⚠️ SO THE MEMO IS A BURST CACHE, NOT A SESSION CACHE. Expect hits within one AA search or a
    // user retyping, and misses across a session. That is the whole intended benefit; the 401 path below
    // is what makes it SAFE, and it would have had to exist even with no cache at all.
    //
    // ⚠️ FINGERPRINTED ON (arl, sid) RATHER THAN INVALIDATED BY A HOOK. A credential change -
    // re-login, ARL refresh, session rotation - changes the hash, so the next call re-exchanges with no
    // invalidate() call anywhere. The alternative meant editing handleArlExpiration and every credential
    // writer, i.e. touching guards whose reasons are recorded elsewhere, and going silently stale the day
    // a fourth writer appears. A fingerprint cannot be forgotten.
    // [CORRECTED 2026-12-28] Not on the sid any more: it changes while the token is still good, and dropping the token for it broke
    // lyrics that were working while Deezer refused new ones. Which token is used, and what follows a refusal, is PipeTokens.
    private val pipeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val pipeTokens = PipeTokens(
        { session.credentials }, ::requestPipeToken, ::renewPipeArl,
        // [2026-12-29] Only for a mix opened in the car: the renewal its folder must not wait for. Nothing escapes it (PipeTokens.get).
        background = { block -> pipeScope.launch { block() } },
    )

    // ⚠⚠ [CORRECTED 2026-10-09] THIS USED android.util.Base64 WITH A COMMENT EXPLAINING THAT
    // java.util.Base64 IS API 26 AND minSdk IS 24. BOTH HALVES WERE WRONG, AND THE COMMENT ASSERTED
    // SOMETHING NOBODY HAD CHECKED. deezer-extension/ext is a PLAIN JVM MODULE - `java-library` plus
    // `org.jetbrains.kotlin.jvm`, no Android plugin - so there is no android.* on this classpath at all
    // and minSdk does not apply to it. It failed to compile with "Unresolved reference 'android'".
    // ⚠️ okio's decodeBase64 IS THE RIGHT TOOL AND IT WAS VERIFIED, NOT ASSUMED: a JWT payload is
    // base64URL (`-` and `_`), and okio 3.15.0's commonMain/okio/Base64.kt:68-70 reads
    // `c == '+' || c == '-'` and `c == '/' || c == '_'` - one decoder accepting BOTH alphabets, and
    // lenient about missing padding, which JWTs also omit. okio arrives transitively with OkHttp.
    // ⚠️ AND THE PARSE IS NON-SUSPEND ON PURPOSE. decodeJson is `suspend` (it hops to
    // Dispatchers.IO), which this cannot call and should not want to: the payload is a few dozen bytes
    // and the hop would cost more than the parse. The companion's own `json` instance parses in place.
    private fun jwtExpiryMs(token: String): Long? = runCatching {
        val payload = token.split('.').getOrNull(1)?.decodeBase64()?.utf8()
            ?: return@runCatching null
        val claims = json.parseToJsonElement(payload).jsonObject
        (claims["exp"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.times(1000)
    }.getOrNull()

    private suspend fun requestPipeToken(sent: DeezerCredentials): PipeTokens.Token {
        val request = Request.Builder()
            .url("https://auth.deezer.com/login/arl?jo=p&rto=c&i=c")
            .post(RequestBody.EMPTY)
            .headers(Headers.headersOf("Cookie", "arl=${sent.arl}; sid=${sent.sid}"))
            .build()
        return pipeTokenOf(clientNP.newCall(request).await().use { it.body.string() })
    }

    /** The token in login/arl's answer, or its refusal ([DeezerPipeArlRefusedException]). */
    internal suspend fun pipeTokenOf(body: String): PipeTokens.Token {
        if (body.refusesPipeArl()) throw DeezerPipeArlRefusedException(body.trim().take(NON_OBJECT_PEEK_BYTES))
        val token = decodeJson(body)["jwt"]?.jsonPrimitive?.contentOrNull ?: throw Exception("Deezer pipe auth returned no jwt")
        return PipeTokens.Token(token, jwtExpiryMs(token) ?: (System.currentTimeMillis() + PIPE_JWT_FALLBACK_TTL_MS))
    }

    /**
     * [2026-12-28] A NEW ARL FOR A SESSION WHOSE GATEWAY STILL WORKS (proposed 2026-12-19, f57e8013), for PipeTokens. True when the session
     * was renewed. ⚠️ THE SESSION IS IN USE, so nothing here may harm it: it never sets credentialsRejected or arlExpired, never asks to sign
     * in, and changes the credentials only after success, for the same account (DeezerSession.renewFor). Called only from a lyrics or
     * Made for You request (PipeTokens' patient callers), never from start-up or a login (the 1108 rule).
     * - Email and password (also a web sign-in or a linked TV that has them): signs in again IN A SESSION OF ITS OWN. passwordLogin on the
     *   live one would first replace its sid and token with a signed-out visitor's, and a refusal would then leave a working login broken.
     *   [2026-12-29] The same sign-in callApi's re-logins use ([sharedSignIn]).
     * - Otherwise, or when that was refused (a pasted ARL, a linked TV without a password, a sign-in through another service): the ARL
     *   Deezer gives for the sid in use, taken only if it belongs to this account on its own ([userIdForArl]; a signed-out sid gets a
     *   visitor's ARL [CORRECTED 2026-12-29: measured, it gets NEED_USER_AUTH_REQUIRED and no ARL]), then a new sid from the ARL ([renewSessionFromArl], unchanged, which has no account check of its own).
     * [2026-12-29] BOTH WAYS SAVE THE NEW ARL over the stored user (DeezerSession.onUserRenewed). The second one did so only through
     * renewSessionFromArl, so when that step failed the new ARL was used but gone after a restart: see [keepingArl].
     */
    private suspend fun renewPipeArl(stale: DeezerCredentials): Boolean = withTimeoutOrNull(PIPE_ARL_RENEWAL_MS) {
        if (stale.arl.isEmpty() || !hasUserId) return@withTimeoutOrNull false
        if (stale.email.isNotEmpty() && stale.pass.isNotEmpty() && !session.credentialsRejected &&
            try {
                sharedSignIn("arl", "login/arl") { it.arl == stale.arl }
                session.credentials.arl != stale.arl
            } catch (_: DeezerAuthRejectedException) {
                false
            } catch (_: ClientException.LoginRequired) {
                false
            }
        ) return@withTimeoutOrNull true
        val fromSid = arlForSid(session.credentials)?.takeIf { it != session.credentials.arl }
        val user = fromSid?.let { userForArl(it) }?.takeIf { it.userId() == stale.userId }
        if (fromSid != null && user != null && session.renewFor(stale) { it.copy(arl = fromSid) })
            keepingArl(fromSid, user) { renewSessionFromArl(session.credentials.token) }
        else renewSessionFromArl(session.credentials.token)
    } ?: throw IOException("Deezer ARL renewal took too long")

    /**
     * [2026-12-29] Runs [renewSession] with [arl] already in the session, and saves [arl] over the stored user however that ends, a
     * cancellation or the time limit included. True: the ARL is new even when the sid could not be. Last, so it also corrects a renewal
     * by the gateway that began with the old ARL and saved that one. Nothing is saved when the session has another ARL or account by then.
     */
    internal suspend fun keepingArl(arl: String, user: JsonObject, renewSession: suspend () -> Boolean): Boolean {
        try {
            renewSession()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        } finally {
            val current = session.credentials
            if (current.arl == arl && current.userId == user.userId()) session.notifyUserRenewed(storedUser(user, current))
        }
        return true
    }

    // Same fields as makeUser builds, so the stored user keeps its name and picture.
    private fun storedUser(user: JsonObject, current: DeezerCredentials): User {
        fun text(key: String) = (user[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return User(
            id = current.userId,
            name = text("BLOG_NAME"),
            cover = "https://cdn-images.dzcdn.net/images/user/${text("USER_PICTURE")}/100x100-000000-80-0-0.jpg".toImageHolder(),
            extras = mapOf(
                "arl" to current.arl,
                "user_id" to current.userId,
                "sid" to current.sid,
                "token" to current.token,
                "license_token" to current.licenseToken,
                "email" to current.email,
                "pass" to current.pass
            ) + loginSourceExtra()
        )
    }

    /**
     * Signs in with [stale]'s email and password in a session of its own, then replaces the login in use in one step (DeezerSession.renewFor)
     * and saves it over the stored user. Writes nothing when the user signed out or switched meanwhile, or when the email belongs to another
     * account than [stale]'s. Used by [sharedSignIn] only.
     */
    private suspend fun signInApart(stale: DeezerCredentials) {
        val apart = DeezerSession(session.settings).apply { loginSource = session.loginSource }
        val user = try {
            DeezerApi(apart).run {
                getArlByEmail(stale.email, stale.pass)
                makeUser(stale.email, stale.pass).first()
            }
        } catch (e: DeezerAuthRejectedException) {
            // Another email or password by now (the user is signing in): this refusal is not about that one.
            if (session.credentials.run { email != stale.email || pass != stale.pass }) return
            throw if (stale.signInTry == null) e else DeezerAuthRejectedException(e.errorText, duringTry = true)
        }
        if (user.id != stale.userId && stale.userId.isNotBlank() && stale.userId != "0") return
        fun extra(key: String) = user.extras[key].orEmpty()
        val renewed = session.renewFor(stale) {
            it.copy(arl = extra("arl"), sid = extra("sid"), token = extra("token"), userId = user.id, licenseToken = extra("license_token"))
        }
        if (!renewed) return
        session.isArlExpired(false)
        session.notifyUserRenewed(user)
    }

    // user.getArl with the sid alone, as the last step of getArlByEmail. A raw request, so callApi's re-login branches stay out of it.
    private suspend fun arlForSid(current: DeezerCredentials): String? {
        val url = "https://www.deezer.com/ajax/gw-light.php".toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("method", "user.getArl")
            .addQueryParameter("input", "3")
            .addQueryParameter("api_version", "1.0")
            .addQueryParameter("api_token", current.token)
            .build()
        val headers = staticHeaders.newBuilder().add("Cookie", "sid=${current.sid.sanitizeHeader()}").build()
        val body = client.newCall(Request.Builder().url(url).get().headers(headers).build()).await().use { it.body.string() }
        return (decodeJson(body)["results"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    /**
     * One POST to pipe.deezer.com for an already-built GraphQL body.
     *
     * ⚠️ TAKES THE BUILT `params`, NOT (name, query, variables), AND THAT IS DELIBERATE. Each
     * caller keeps its own query literal where it already lives - those strings carry `$` sigils and
     * escaped newlines, and moving them is how a query silently becomes a different query.
     *
     * ⚠️ THE 401 RETRY IS WHY THE MEMO ABOVE IS SAFE, and the old note already required it
     * independently of any cache. A cached token can expire between our expiry check and the server
     * reading it - `exp` is the issuer's clock, not ours. One retry, only on 401, only once: that turns
     * the race into a slow request instead of a failed one. Retrying any other status would retry real
     * errors, and retrying twice would hide a genuinely dead ARL behind a delay.
     * [CORRECTED 2026-12-28] A 401 is not how pipe refuses a token: measured that day, an expired token gets HTTP 200 with a
     * JwtTokenExpiredError (a bad one JwtTokenInvalidError), so the retry never ran. Both count now (refusesPipeToken); still one retry, and no other error is retried.
     */
    // ⚠️ `params` IS THE ENCODED JSON **STRING**, NOT A JsonObject - encodeJson returns String (it
    // is the same value the gateway path feeds to toRequestBody). Typing it JsonObject compiled nowhere:
    // all three callers pass encodeJson's result and toRequestBody has no JsonObject overload.
    private suspend fun pipeGraphQl(
        params: String, patient: Boolean = false, byUser: Boolean = false, inBackground: Boolean = false,
    ): JsonObject {
        suspend fun post(token: String) = clientNP.newCall(
            Request.Builder()
                .url("https://pipe.deezer.com/api")
                .post(params.toRequestBody())
                .headers(
                    Headers.headersOf(
                        "Authorization", "Bearer $token",
                        "Content-Type", "application/json"
                    )
                )
                .build()
        ).await()

        val token = pipeTokens.get(patient, byUser, inBackground = inBackground)
        val response = post(token)
        if (response.code == 401) response.close()
        else {
            val answer = response.use { decodeJson(it.body.string()) }
            if (!answer.refusesPipeToken()) return answer
        }
        return post(pipeTokens.get(patient, byUser, refused = token, inBackground = inBackground)).use { decodeJson(it.body.string()) }
    }

    /**
     * "Does Deezer still have a playable media node for each of these ids?" - one batched
     * `tracksByIds` per [PIPE_AVAIL_CHUNK] against pipe.deezer.com, answering per id.
     *
     * An id appears in the returned map ONLY when its node resolved and nothing in `errors[]` named
     * it; the value is `media != null`. ABSENT MEANS UNKNOWN, NEVER UNAVAILABLE - see
     * [markUnplayable], the only consumer, which fails open on every absence.
     *
     * ⚠⚠ WHY `media` AND NOT `rights`, WHICH IS THE OBVIOUS FIELD. The pipe
     * schema's own doc on Track.media: it "will be populated only if some rights can be computed. In
     * some case, it will be null, meaning the track cannot be read at all. Consider using this field
     * for simple availability check". The rights subtree (media.rights.sub.available,
     * media.rights.user.full) is the ACCOUNT/OFFER axis and must not be used: DeezerParser.toTrack's
     * closure records a track with RIGHTS={} that PLAYS (69106336, verified on device), so a
     * rights-shaped signal greys out playable tracks. `mediaRights`, the "deep check" that doc
     * mentions, does not exist as a field in the recorded schema - only in that sentence.
     * ⚠⚠ MEASURED, NOT INFERRED, 2026-10-25 ON THE LIVE LIKED LIST. 50 of 117
     * ids read media == null, and all 50 are ONE pulled release ("Karaoke Hits: Elvis Presley",
     * Original Backing Tracks), all STATUS=3, none carrying a FALLBACK - device-confirmed unplayable.
     * Every control resolved with media PRESENT: 3135556 and 15034635 (play), 67239974 (plays via
     * its substitute) and 69106336 - the RIGHTS={} case - whose media resolved through substitute
     * 3786363902. So media is strictly sharper than RIGHTS on the very id that refuted RIGHTS.
     * ⚠️ THE SIGNAL IS NOT A COUNTRY LIST, AND THE DISTINCTION MATTERS. The
     * public-REST predicate for these same tracks is "available_countries PRESENT AND EMPTY" -
     * available in zero countries, 3/3 on the dead ids against ~249 for a live control. That is
     * REMOVED FROM THE CATALOGUE, which cannot be confused with a REGION LOCK (a non-empty list
     * missing the user's country) or with ACCOUNT RIGHTS. gw-light carries no equivalent:
     * favorite_song.getList's records have no AVAILABLE_COUNTRIES at all and deezer.pageTrack's do
     * but only per track, which is why this goes through pipe instead of the records already in hand.
     */
    suspend fun tracksAvailability(ids: List<String>): Map<String, Boolean> {
        val distinct = ids.filter { it.isNotBlank() }.distinct()
        if (distinct.isEmpty()) return emptyMap()
        val out = mutableMapOf<String, Boolean>()
        // Still one chunk at a time (Oct 26), but each one fails open after PIPE_AVAIL_TIMEOUT_MS: the request
        // is cancelled (ContinuationCallback.await cancels the call) and its ids stay unknown.
        val store = availabilityStore()
        distinct.chunked(PIPE_AVAIL_CHUNK).forEach { chunk ->
            val verdicts = withTimeoutOrNull(PIPE_AVAIL_TIMEOUT_MS) { availabilityChunk(chunk) }.orEmpty()
            out += verdicts
            val now = System.currentTimeMillis()
            verdicts.forEach { (id, available) -> store[id] = Verdict(available, now, now) }
        }
        // Only answers are written: an id with no answer keeps whatever verdict it had (2026-11-07).
        if (out.isNotEmpty()) saveAvailability()
        return out
    }

    /**
     * ⚠⚠ IN-MEMORY VERDICTS, SO THE CHECK NEVER HAS TO BLOCK A LIST (2026-11-02). Every [tracksAvailability]
     * answer is kept here for [AVAIL_TTL_MS]: a list load applies what is known at once ([markKnown]) and checks
     * the rest in the background (DeezerExtension.checkAvailabilityLater), and the stream path asks
     * [isKnownDead] so a song found dead after it was queued still skips at zero ladder requests.
     * Process memory only - nothing here is persisted, so the Oct 25 rule (a stored verdict must not outlive a
     * list reload) is not touched; an id older than the TTL is simply checked again.
     * [CORRECTED 2026-11-07] Now kept on disk (AVAIL_STORE_KEY in the extension's settings), by track id with the time
     * each was checked, and applied by every list route before any request. The Oct 25 rule no longer holds for these
     * verdicts: what keeps a stored one honest is the re-check, in the background, once it is older than
     * AVAIL_RECHECK_MS ([dueIds]), and on any reload the user asks for ([markForRecheck]). An answer replaces it either
     * way; a failed or missing answer leaves it as it was. Why: on 1172/1173 dead liked songs showed as playable, because
     * the liked list applied verdicts only at load time and the screen never updated after the check, while the
     * Favorite tracks tile (the playlist path, which marks in place) greyed them. Verdicts for ids no list has shown
     * for AVAIL_UNSEEN_DROP_MS are dropped.
     */
    private class Verdict(val available: Boolean, val checkedAt: Long, val seenAt: Long)

    private val availability = ConcurrentHashMap<String, Verdict>()

    @Volatile
    private var availabilityLoaded = false

    // [availability], read from disk the first time settings exist. An answer already in memory wins over the disk copy.
    private fun availabilityStore(): ConcurrentHashMap<String, Verdict> {
        if (availabilityLoaded) return availability
        synchronized(availability) {
            if (availabilityLoaded) return availability
            val settings = session.settings ?: return availability
            val now = System.currentTimeMillis()
            settings.getString(AVAIL_STORE_KEY)?.split(';')?.forEach { entry ->
                val fields = entry.split(',')
                if (fields.size != 4 || fields[0].isBlank()) return@forEach
                val checkedAt = fields[2].toLongOrNull() ?: return@forEach
                val seenAt = fields[3].toLongOrNull() ?: return@forEach
                if (now - seenAt > AVAIL_UNSEEN_DROP_MS) return@forEach
                availability.putIfAbsent(fields[0], Verdict(fields[1] == "1", checkedAt, seenAt))
            }
            availabilityLoaded = true
        }
        return availability
    }

    // Writes [availability] back, dropping ids unseen for AVAIL_UNSEEN_DROP_MS. Not before it was read, so a partial
    // memory copy never overwrites the disk one.
    private fun saveAvailability() {
        val settings = session.settings ?: return
        if (!availabilityLoaded) return
        val now = System.currentTimeMillis()
        synchronized(availability) {
            availability.entries.removeIf { now - it.value.seenAt > AVAIL_UNSEEN_DROP_MS }
            settings.putString(
                AVAIL_STORE_KEY,
                availability.entries.filter { ',' !in it.key && ';' !in it.key }.joinToString(";") { (id, v) ->
                    "$id,${if (v.available) 1 else 0},${v.checkedAt},${v.seenAt}"
                }
            )
        }
    }

    private fun knownVerdict(id: String): Boolean? = availabilityStore()[id]?.available

    // [CORRECTED 2026-11-07] Was unknownIds ("no verdict, or older than the TTL"). Now the ids of [tracks] due a check:
    // no verdict, or one checked AVAIL_RECHECK_MS ago or more (or flagged by [markForRecheck]).
    fun dueIds(tracks: List<Track>): List<String> {
        val store = availabilityStore()
        val now = System.currentTimeMillis()
        return tracks.map { it.id }.filter { id ->
            id.isNotBlank() && store[id].let { it == null || now - it.checkedAt >= AVAIL_RECHECK_MS }
        }.distinct()
    }

    // FALLBACK belt as in markUnplayable: a grafted row plays through its substitute and is never dead here.
    fun isKnownDead(id: String, fallbackId: String?): Boolean =
        fallbackId.isNullOrBlank() && knownVerdict(id) == false

    // Drops these rows' verdicts so the next check asks again (2026-11-02). For an explicit reload - pull-to-refresh
    // or any app-side cache bust, which pass AVAILABILITY_RECHECK_EXTRA - so a verdict never outlives a reload the
    // user asked for (the Oct 25 rule). A plain open still reuses them for AVAIL_TTL_MS.
    // [CORRECTED 2026-11-07] Was forgetVerdicts. It no longer drops anything: each row's verdict is kept and marked due
    // (checkedAt = 0), so it still applies and the next check asks again regardless of age. A failed answer leaves it due.
    fun markForRecheck(tracks: List<Track>) {
        val store = availabilityStore()
        var changed = false
        tracks.forEach { track ->
            val v = store[track.id] ?: return@forEach
            if (v.checkedAt != 0L) {
                store[track.id] = Verdict(v.available, 0L, v.seenAt)
                changed = true
            }
        }
        if (changed) saveAvailability()
    }

    // Applies the verdicts already known, with no request. Every other row is left byte-identical.
    // [2026-11-07] Also moves each known id's seenAt (at most once per AVAIL_SEEN_STEP_MS), which is what keeps a
    // verdict for a song still in some list from being dropped.
    fun markKnown(tracks: List<Track>): List<Track> {
        val store = availabilityStore()
        val now = System.currentTimeMillis()
        var touched = false
        val marked = tracks.map { track ->
            store[track.id]?.let { v ->
                if (now - v.seenAt >= AVAIL_SEEN_STEP_MS) {
                    store[track.id] = Verdict(v.available, v.checkedAt, now)
                    touched = true
                }
            }
            if (isKnownDead(track.id, track.extras[FALLBACK_ID_EXTRA]))
                track.copy(isPlayable = Track.Playable.No(NOT_AVAILABLE_REASON))
            else track
        }
        if (touched) saveAvailability()
        return marked
    }

    /**
     * One chunk. Returns an EMPTY map for anything it cannot interpret, which the caller then reads
     * as "unknown" for every id in the chunk.
     *
     * ⚠️ KEYED ON THE NODE'S OWN `id`, NEVER ON ARRAY POSITION. `tracksByIds`
     * returns a NULLABLE list, so a dropped or reordered null would shift every id by one and attach
     * a dead track's verdict to a playable one. Position is used for ONE thing only - matching an
     * `errors[]` path, which is expressed positionally and has no other form.
     */
    private suspend fun availabilityChunk(chunk: List<String>): Map<String, Boolean> {
        fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
        val params = encodeJson {
            put("operationName", "Avail")
            put("query", $$"query Avail($ids: [String!]!) { tracksByIds(ids: $ids) { id media { id } } }")
            putJsonObject("variables") {
                putJsonArray("ids") { chunk.forEach { add(it) } }
            }
        }
        // Covers throw, non-200 (the body then fails to decode) and unparseable alike - all three are
        // the same answer here, which is "no verdict for this chunk".
        val body = runCatching { pipeGraphQl(params) }
            .getOrNull() ?: return emptyMap()
        val nodes = body["data"].objOrNull()?.get("tracksByIds").arrOrNull()
            ?: return emptyMap()
        // A partial GraphQL error is normal on this host - searchTracksPipe's note records an HTTP 200
        // carrying BOTH good rows and a TrackMediaNotFoundException. So a per-node error excludes only
        // ITS index, while an error with no tracksByIds/<i> path is unscoped and discards the chunk:
        // there is no way to tell which ids it affected.
        val failedIndices = mutableSetOf<Int>()
        body["errors"].arrOrNull()?.forEach { entry ->
            val path = (entry as? JsonObject)?.get("path").arrOrNull()
            val head = (path?.getOrNull(0) as? JsonPrimitive)?.contentOrNull
            val index = (path?.getOrNull(1) as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            if (head == "tracksByIds" && index != null) failedIndices += index
            else return emptyMap()
        }
        val verdicts = mutableMapOf<String, Boolean>()
        nodes.forEachIndexed { index, element ->
            if (index in failedIndices) return@forEachIndexed
            // A null node (an id pipe cannot resolve as a Track at all) falls out here and stays
            // absent from the map - unknown, not unavailable.
            val node = element as? JsonObject ?: return@forEachIndexed
            val id = node.s("id") ?: return@forEachIndexed
            verdicts[id] = node["media"].objOrNull() != null
        }
        return verdicts
    }

    /**
     * [tracksAvailability]'s only consumer: stamps Playable.No on the rows Deezer no longer carries
     * and leaves every other row byte-identical.
     *
     * ⚠⚠ FAIL OPEN ON EVERY UNCERTAINTY, AND THE LIST IS EXHAUSTIVE BECAUSE THE
     * COST IS ASYMMETRIC. A missed dead track costs ONE INSTANT SKIP; a wrongly-marked live track is a
     * row the user CANNOT PLAY AT ALL - MediaHeaderAdapter hides the play button and ShelfViewHolder
     * reroutes the tap to onMediaClicked. So the map is consulted for a `false` and nothing else.
     * Request threw, non-200, unparseable, null `data`, an unscoped `errors[]` entry, a per-node
     * `errors[]` path, a null node, a node with no id: every one of those leaves the id ABSENT, and
     * an absent id keeps Playable.Yes.
     * ⚠⚠ THE FALLBACK BELT, WHICH IS TODAY A BELT OVER AN EMPTY POPULATION. A
     * row carrying FALLBACK_ID is never marked, whatever pipe says. The measured data does not need
     * it - all 50 media-null ids carry no FALLBACK, and pipe resolves a graft's substitute ITSELF
     * (67239974 answered media.id = 3427782381, its own FALLBACK_ID; gw FALLBACK and pipe media.id
     * agreed 16/16 across the liked list with equal durations, and there were no pipe-only
     * substitutes). But a grafted favourite PLAYS THROUGH that substitute, so marking one would grey
     * out a track that works. One cheap guard against the only false positive that matters.
     * ⚠️ THE VERDICT MUST NOT OUTLIVE THE LIST, AND THAT IS ENFORCED
     * ELSEWHERE. Track.isPlayable is a FIELD, so HistoryEntity.toSlim's `copy` carried it into the
     * persisted queue and history rows - where StreamableLoader.loadServer throws on any non-Yes
     * value before making a request and nothing re-checks it. toSlimKeepingRoutingKeys resets it to
     * Yes for exactly this reason; see the note at resetPlayable.
     * ⚠️ [CORRECTED 2026-10-26] THIS SAID "NO QUEUE FILTERING,
     * DELIBERATELY", AND THAT DECISION WAS REVERSED THE NEXT DAY. The reasoning it gave still holds
     * as far as it goes - a marked row in the queue skips instantly at zero requests, instead of
     * ~22 Deezer calls down createStreamableForQuality's ladder - but it treated the remaining skip
     * as free, and 50 adjacent dead tracks in one pulled album is 50 silent gaps the listener still
     * hears. Marked tracks are now dropped when a queue is BUILT FROM A LIST:
     * MediaItemUtils.droppingUnplayable, called from FeedClickListener's declared branch, its
     * visible-run fallback and onPlayClicked, from AndroidAutoCallback's declared and context
     * branches, and from PlayerCallback's freshContextUpcoming and playItem.
     * ⚠️ THE SKIP PATH IS STILL THE SAFETY NET AND MUST STAY: this verdict
     * does not exist for other extensions, is stripped from everything persisted
     * (HistoryEntity.resetPlayable), and cannot see a track that dies between the list load and the
     * tap. A restored queue therefore still relies entirely on the silent skip, the catalogue-dead
     * breaker exemption and the crossfade decline.
     */
    // [2026-11-02] Asks only for the ids with no fresh verdict, then applies every known one - same result as
    // before for a cold list, and no request at all for one checked within AVAIL_TTL_MS.
    // [CORRECTED 2026-11-07] Within AVAIL_RECHECK_MS (24 h) now, and the verdicts it applies may be older: see dueIds.
    suspend fun markUnplayable(tracks: List<Track>): List<Track> {
        if (tracks.isEmpty()) return tracks
        tracksAvailability(dueIds(tracks))
        return markKnown(tracks)
    }

    //<============= Util =============>

    private val deezerUtil by lazy { DeezerUtil(this) }

    /**
     * Pushes RECOMMENDATION_COUNTRY to the account, at most once per distinct value per session.
     *
     * ⚠⚠ TWO GUARDS, AND THEY EXIST FOR DIFFERENT REASONS - do not collapse them.
     *   NULL means the resolver could not validate a country (see DeezerCountries.resolveApiCountry).
     *     Sending nothing leaves the account's own preference intact, which is the safe answer.
     *   UNCHANGED means we already pushed this exact value successfully in this session. The only
     *     caller is DeezerSearchClient.browseFeed, which runs on EVERY Search/Browse load, so without
     *     this the same account preference was re-written on every browse - a redundant gateway write
     *     per screen, on the one endpoint family a shared-account rate limit would notice first.
     * ⚠️ RECORDED ONLY ON SUCCESS, so a failed push is retried on the next browse rather than
     * being latched as done. The memo lives on DeezerSession and is cleared by
     * DeezerExtension.setLoginUser - RECOMMENDATION_COUNTRY is PER ACCOUNT, so a user switch must be
     * able to push again even when the resolved value has not changed.
     */
    suspend fun updateCountry() {
        val resolved = country ?: return
        if (resolved == session.lastSentCountry) return
        deezerUtil.updateCountry(resolved)
        session.setLastSentCountry(resolved)
    }

    suspend fun log(track: Track) = deezerUtil.log(track, userId)

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun decodeJsonStream(source: BufferedSource, code: Int) = withContext(Dispatchers.Default) {
        // Empty/truncated body (transient: dropped connection, 5xx with nobody, WAF/rate-limit) ->
        // fail with a clear retryable IOException instead of a raw JsonDecodingException
        // "Expected start of the object '{', but had 'EOF'". exhausted() is robust for chunked
        // responses where contentLength() is -1.
        if (source.exhausted()) throw IOException("Empty response body from Deezer (HTTP $code)")
        // Same guard as decodeJson below, on the streaming path. Peek rather than read: peek() gives a
        // read-ahead view that leaves `source` untouched for the real decode.
        source.peek().let { peek ->
            val buf = ByteArray(NON_OBJECT_PEEK_BYTES)
            val n = peek.read(buf)
            if (n > 0) requireJsonObject(String(buf, 0, n), "HTTP $code")
        }
        json.decodeFromStream<JsonObject>(source.inputStream())
    }

    suspend fun decodeJson(raw: String): JsonObject = withContext(Dispatchers.IO) {
        if (raw.isBlank()) throw IOException("Empty response body from Deezer")
        requireJsonObject(raw, null)
        json.decodeFromString<JsonObject>(raw)
    }

    private val NON_OBJECT_PEEK_BYTES = 200

    // ⚠⚠ A REFUSAL MUST NOT SURFACE AS A SYNTAX ERROR - SAME HOUSE RULE AS callApi's
    // GATEWAY-ERROR AND decodeJson's empty-body check, extended to the case that actually bit.
    // MEASURED (Crashlytics, 2026-09-12, tapping a "Made for You" tile): auth.deezer.com/login/arl
    // returned the body `"Invalid Arl provided"` and we reported
    // `JsonDecodingException: Expected start of the object '{', but had '"' instead at path: $`.
    // Deezer told us exactly what was wrong and the decoder threw that away.
    // ⚠️ THE BODY IS VALID JSON - A STRING PRIMITIVE - WHICH IS WHY A "NOT JSON" SNIFF WOULD
    // MISS IT. AddViewModel.getExtensionList guards `body.trimStart().startsWith("<")`, i.e. HTML ONLY; a
    // bare quoted string starts with `"` and sails straight through that shape of check. Testing for the
    // OBJECT we actually require, rather than for particular kinds of non-object, covers HTML, bare
    // strings, arrays and plain text in one condition and cannot be out-guessed by a new body shape.
    // ⚠️ IOException, MATCHING THE EMPTY-BODY PRECEDENT ABOVE, AND THAT IS A JUDGEMENT CALL
    // WORTH KNOWING ABOUT: from inside a decoder we cannot tell an auth refusal from a WAF page or a
    // truncated response, and the existing convention treats "the body is not what we asked for" as
    // transport-shaped and retryable. The observed case supports that - the ARL was fine before and after,
    // and the gateway kept working throughout. If a NON-transient refusal ever needs to surface as an auth
    // error instead, the discriminator is the body text, which this message now preserves.
    //
    // ⚠⚠ AND THIS IS NOW THE THIRD MEMBER OF A FAMILY THAT ALREADY HAS A RECORDED
    // CLASSIFICATION PROBLEM. NAMED TOGETHER HERE SO THE NEXT PERSON FINDS ALL THREE AT ONCE RATHER THAN
    // DISCOVERING THIS ONE BY ACCIDENT:
    //     1. "Empty response body from Deezer (HTTP N)"   decodeJsonStream, exhausted() guard
    //     2. "API call failed with status ..."            callApi
    //     3. "Deezer returned a non-object body: ..."     this
    // THE RECORDED PROBLEM: all three are GENUINELY TRANSIENT, NONE CARRIES A JDK NETWORK TYPE, and
    // IOException CANNOT BE EXCLUDED WHOLESALE by a classifier because it is the SUPERTYPE of
    // InvalidResponseCodeException. So "treat IOException as transient" over-matches and "match on JDK
    // network types" under-matches; the existing entry records this as having NO MITIGATION in the full
    // version. A third throw does not make that worse - it was already unresolved - but a future
    // classifier now has three strings to account for, not two.
    // ⚠️ IF ONE IS EVER FIXED, FIX THEM AS A SET. They share a chokepoint, a shape and a
    // failure mode; splitting them leaves the classifier half-right, which is how this got recorded as
    // unmitigated in the first place.
    private fun requireJsonObject(head: String, ctx: String?) {
        val first = head.trimStart().firstOrNull() ?: return
        if (first == '{') return
        val where = ctx?.let { " ($it)" } ?: ""
        throw IOException(
            "Deezer returned a non-object body$where: ${head.trim().take(NON_OBJECT_PEEK_BYTES)}"
        )
    }

    suspend fun encodeJson(raw: JsonObjectBuilder.() -> Unit = {}): String = withContext(Dispatchers.IO) {
        json.encodeToString(buildJsonObject(raw))
    }
}

// [2026-12-28] pipe's own error types for a token it does not take: JwtTokenExpiredError, JwtTokenInvalidError, JwtTokenMissingError.
internal fun JsonObject.refusesPipeToken() = this["errors"].arrOrNull().orEmpty().any {
    it.objOrNull()?.get("type")?.jsonPrimitive?.contentOrNull?.startsWith("JwtToken") == true
}
