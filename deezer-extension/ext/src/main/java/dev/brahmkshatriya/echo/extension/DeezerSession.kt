package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.User
import dev.brahmkshatriya.echo.common.settings.Settings
import java.util.concurrent.atomic.AtomicReference

class DeezerSession(
    var settings: Settings? = null,
    @Volatile var arlExpired: Boolean = false
) {

    data class DeezerCredentials(
        val arl: String,
        val sid: String,
        val token: String,
        val userId: String,
        val licenseToken: String,
        val email: String,
        val pass: String,
        // [2026-12-29] TEMPORARY, for DeezerApi.sharedSignIn's log line and removed with it: the sid [token] was saved beside.
        val tokenSid: String = "",
        // [2026-12-29] Only while the sign-in screen tries a login: that try, and the login to put back if it fails. See [startTry].
        val signInTry: SignInTry? = null,
        val before: DeezerCredentials? = null,
    ) {
        fun after(previous: DeezerCredentials) = if (token != previous.token) copy(tokenSid = sid) else this
    }

    /** One try on the sign-in screen. [source]: the [loginSource] that goes with the login to put back. */
    class SignInTry(@Volatile var source: String = "")

    /**
     * [2026-12-29] A FAILED SIGN-IN PUTS THE LOGIN BACK THAT WAS IN USE (the user's decision: inside Deezer only, not in the app for every
     * extension, where a sign-in in several steps could break). DeezerExtension.onLogin and webViewRequest.onStop write the typed login into
     * the session before they know it is good, so a wrong password left it there and Deezer asked to sign in until a restart.
     * NOTHING NEWER IS UNDONE: a whole login that arrives during the try, from setLoginUser (switch, sign-out) or a silent sign-in, becomes
     * the one to put back ([updateCredentials], [renewFor], [keepSession]). A second try keeps the first one's, not its leftovers.
     * No setLoginUser, network or database here (the 1108 rule).
     */
    fun startTry(): SignInTry {
        val started = SignInTry()
        val old = credentialsRef.getAndUpdate { it.copy(signInTry = started, before = it.before ?: it) }
        started.source = old.signInTry?.source ?: loginSource
        return started
    }

    /** The try worked: its login stays, exactly as written. */
    fun keepTry(done: SignInTry) {
        credentialsRef.updateAndGet { if (it.signInTry === done) it.copy(signInTry = null, before = null) else it }
    }

    /** The try failed or was cancelled. Nothing happens when a newer try has begun: that one puts the login back. */
    fun undoTry(failed: SignInTry) {
        val old = credentialsRef.getAndUpdate { if (it.signInTry === failed) it.before ?: it else it }
        if (old.signInTry === failed) loginSource = failed.source
    }

    private val credentialsRef = AtomicReference(
        DeezerCredentials("", "", "", "", "", "", "")
    )

    var credentials: DeezerCredentials
        get() = credentialsRef.get()
        private set(value) = credentialsRef.set(value)

    fun updateCredentials(
        arl: String? = null,
        sid: String? = null,
        token: String? = null,
        userId: String? = null,
        licenseToken: String? = null,
        email: String? = null,
        pass: String? = null
    ) {
        // Every value given: a login delivered whole (DeezerExtension.setLoginUser), which a running try must not undo. See [startTry].
        val whole = listOf(arl, sid, token, userId, licenseToken, email, pass).all { it != null }
        val updated = credentialsRef.updateAndGet { current ->
            val new = current.copy(
                arl = arl ?: current.arl,
                sid = sid ?: current.sid,
                token = token ?: current.token,
                userId = userId ?: current.userId,
                licenseToken = licenseToken ?: current.licenseToken,
                email = email ?: current.email,
                pass = pass ?: current.pass
            ).after(current)
            if (whole && new.signInTry != null) new.copy(before = new.alone()) else new
        }
        if (whole) updated.signInTry?.source = loginSource
    }

    private fun DeezerCredentials.alone() = copy(signInTry = null, before = null)

    /**
     * [2026-12-28] New credentials for the account of [stale] (DeezerApi.renewPipeArl), all in one step. False, and nothing written, when
     * that account is no longer the one signed in, so a renewal that ends late can never undo a sign-out or a switch.
     * [2026-12-29] The email counts as well as the ARL: a login may be stored without an ARL, and a sign-out clears both.
     * During a try on the sign-in screen ([startTry]), a renewal begun for the login before it goes to that login, not into the try. One for
     * the typed login proves that login good (it has its own token), so it is then the one to put back.
     */
    fun renewFor(stale: DeezerCredentials, renewed: (DeezerCredentials) -> DeezerCredentials): Boolean {
        fun DeezerCredentials.isSameAccount() = (arl.isNotEmpty() || email.isNotEmpty()) && userId == stale.userId && email == stale.email
        fun DeezerCredentials.renew() = if (isSameAccount()) renewed(this).after(this) else this
        fun DeezerCredentials.earlier() = before?.takeIf { signInTry !== stale.signInTry }
        val old = credentialsRef.getAndUpdate { live ->
            val earlier = live.earlier()
            if (earlier != null) return@getAndUpdate live.copy(before = earlier.renew())
            live.renew().let { if (it.before != null && it.token != live.token) it.copy(before = it.alone()) else it }
        }
        return (old.earlier() ?: old).isSameAccount()
    }

    /**
     * [2026-12-29] The sid and token of one deezer.getUserData answer, saved together (DeezerApi.keepSession), and only while the login
     * that asked is still the one in use: a late answer never overwrites a newer session.
     */
    fun keepSession(asked: DeezerCredentials, sid: String, token: String) {
        fun DeezerCredentials.kept() = if (this.sid == asked.sid && arl == asked.arl) copy(sid = sid, token = token, tokenSid = sid) else this
        credentialsRef.updateAndGet { live -> live.kept().let { it.copy(before = it.before?.kept()) } }
    }

    fun isArlExpired(expired: Boolean) {
        arlExpired = expired
    }

    /**
     * Deezer has REFUSED these stored credentials. Distinct from [arlExpired], and the distinction is
     * the point: an expired ARL is RECOVERABLE without the user (re-login silently with the stored
     * email/pass), a refusal is NOT - only the user can fix it.
     *
     * ⚠⚠ IT EXISTS TO MAKE A REPEATED FAILURE CHEAP, NOT TO REMEMBER STATE FOR ITS OWN SAKE.
     * handleArlExpiration runs inside the Injectable INJECTION BLOCK (ExtensionLoader.injected), and
     * Injectable.value() only clears `injections` AFTER the block completes - so a block that throws
     * leaves the injections pending and RE-RUNS ON EVERY LATER value() CALL. Android Auto calls
     * value() for every enabled extension on every browse-root build (Extension<*>.toMediaItem), so
     * without this flag a user with dead credentials submits a fresh rejected login to Deezer on
     * EVERY AA ROOT BUILD - the shared-account rate-limit exposure that getArlByEmail's retry-break
     * exists to bound, reintroduced one level up. With it, the re-run costs a boolean read and a
     * throw. The user still gets the prompt every time; Deezer stops being asked.
     * ⚠️ FREQUENCY, STATED HONESTLY BECAUSE IT IS THE MULTIPLIER: the AA root is built at least
     * once per connect (measured, recorded at AndroidAutoCallback's ROOT-subscription note) and again
     * per RENEGOTIATION (onDisconnected fires per renegotiation, not per connection). HOW OFTEN
     * RENEGOTIATIONS HAPPEN IS NOT MEASURED ANYWHERE - do not repeat the "frequent mid-drive" claim
     * in that file's stale-tile note, which attributes it to the onDisconnected note, which does not
     * say it.
     *
     * Set where a silent re-login is refused; cleared by [DeezerExtension.setLoginUser], which runs on
     * every successful login and on logout. Not persisted - a fresh process retries once, which is
     * correct: the credentials may have been fixed on the Deezer side.
     */
    @Volatile
    var credentialsRejected: Boolean = false
        private set

    fun setCredentialsRejected(rejected: Boolean) {
        credentialsRejected = rejected
    }

    /**
     * The RECOMMENDATION_COUNTRY value last pushed SUCCESSFULLY in this session, or null if none.
     * Read by [DeezerApi.updateCountry] to skip a redundant write; see that function for why.
     *
     * ⚠️ CLEARED BY [DeezerExtension.setLoginUser] FOR A CONCRETE REASON, not for symmetry
     * with [credentialsRejected]: the preference is PER ACCOUNT, so after a logout or a user switch
     * the new account has not been told anything, and a stale memo would skip the push the new
     * account needs. Same chokepoint, same argument - it runs on login, logout and user switch.
     * Not persisted: a fresh process pushes once, which is correct and cheap.
     */
    @Volatile
    var lastSentCountry: String? = null
        private set

    fun setLastSentCountry(country: String?) {
        lastSentCountry = country
    }

    /**
     * ⚠⚠ HOW A RENEWED LOGIN REACHES THE STORED USER (2026-10-31). The extension has no access to the app's
     * user database, so a silent re-login (DeezerApi.callApi's "Invalid CSRF token" branch) used to renew the
     * ARL, sid and token IN MEMORY ONLY: the stored user kept the old ARL, every cold start re-hydrated it,
     * and TvPairingFragment sent THAT ARL to a TV. A dead ARL is served as a guest (user "0", see
     * DeezerApi.hasUserId), so a freshly linked TV got generic Home, a refused favorite_song.getList and a
     * NEED_USER_AUTH_REQUIRED from deezer.userMenu.
     * Set by the app (ExtensionLoader's init), which saves the user over the stored row. Deezer is built in,
     * so this needs no :common change.
     * ⚠️ MUST NOT THROW: it is reached from inside callApi, which onExtensionSelected's injection runs at
     * every cold start before setLoginUser - the 1108 lockout path. Hence the runCatching, and the app
     * side only launches a coroutine.
     */
    @Volatile
    var onUserRenewed: ((User) -> Unit)? = null

    fun notifyUserRenewed(user: User) {
        runCatching { onUserRenewed?.invoke(user) }
    }

    /**
     * [2026-11-11] [LOGIN_SOURCE_WEB] when the current login came from the web sign-in page, "" otherwise (the email/password
     * form, an ARL, or a web login saved before this existed). Set by webViewRequest.onStop and onLogin, re-read from the stored
     * user by setLoginUser, and written into every user the extension builds (DeezerApi.makeUser, renewSessionFromArl), so a
     * renewal saved over the stored user keeps it. Read by DeezerApi.reloginWithStoredPassword only. Never sent to a TV: the
     * pairing payload takes arl, email and password alone (TvPairingFragment).
     */
    @Volatile
    var loginSource: String = ""

    companion object {
        const val LOGIN_SOURCE_KEY = "login_source"
        const val LOGIN_SOURCE_WEB = "web"

        @Volatile
        private var instance: DeezerSession? = null

        fun getInstance(): DeezerSession {
            return instance ?: synchronized(this) {
                instance ?: DeezerSession().also { instance = it }
            }
        }
    }
}