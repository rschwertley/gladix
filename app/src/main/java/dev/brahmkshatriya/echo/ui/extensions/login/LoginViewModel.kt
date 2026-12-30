package dev.brahmkshatriya.echo.ui.extensions.login

import dev.brahmkshatriya.echo.ui.extensions.WebViewUtils.hasWebView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.clients.LoginClient
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.common.models.User
import dev.brahmkshatriya.echo.extension.DeezerDeadArlException
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.get
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getAs
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtensionFlow
import dev.brahmkshatriya.echo.extensions.db.models.UserEntity.Companion.toCurrentUser
import dev.brahmkshatriya.echo.extensions.db.models.UserEntity.Companion.toEntity
import dev.brahmkshatriya.echo.extensions.exceptions.AppException.Companion.toAppException
import dev.brahmkshatriya.echo.ui.extensions.login.AccountEdit.editForm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted.Companion.Eagerly
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class LoginViewModel(
    val extensionLoader: ExtensionLoader,
    val extensionType: ExtensionType,
    val extensionId: String? = null,
) : ViewModel() {
    val extension = extensionLoader.getFlow(extensionType).getExtensionFlow(extensionId)
        .stateIn(viewModelScope, Eagerly, null)

    private val app = extensionLoader.app
    val messageFlow = app.messageFlow
    private val userDao = extensionLoader.db.userDao()
    val loading = MutableStateFlow(true)
    val loadingOver = MutableSharedFlow<Unit>()
    val addFragmentFlow = MutableSharedFlow<FragmentType>()

    sealed class FragmentType {
        data object Selector : FragmentType()
        data object WebView : FragmentType()
        data class CustomInput(val index: Int?) : FragmentType()
        data object SmartLogin : FragmentType()
    }

    private suspend fun loginNotSupported(extName: String?) {
        val login = app.context.getString(R.string.login)
        val message =
            app.context.getString(R.string.x_is_not_supported_in_x, login, extName.toString())
        messageFlow.emit(Message(message))
        loadingOver.emit(Unit)
    }

    fun changeFragment(type: FragmentType) = viewModelScope.launch {
        addFragmentFlow.emit(type)
    }

    // [2026-11-28] Edit mode (AccountEdit): the saved account being edited, and its saved password-field values, which
    // CustomInput sends when its field is left empty. Both are set only by prepareEdit.
    var editOf: String? = null
        private set
    val keptSecrets = mutableMapOf<String, String>()

    /**
     * [2026-11-28] Loads the saved account [userId] for editing: fills [inputs] from its extras under each field's key and
     * returns the index of the form it declared (AccountEdit.GLADIX_EDIT_FORM), or null when it cannot be edited (gone,
     * undeclared, Deezer, or the extension has no such form). Password fields go to [keptSecrets] instead of the screen.
     */
    suspend fun prepareEdit(userId: String): Int? {
        val extension = extension.first { it != null }!!
        val id = extensionId ?: return null
        val stored = userDao.getUser(extensionType, id, userId)?.user?.getOrNull() ?: return null
        val formKey = stored.editForm(id) ?: return null
        val client = extension.instance.value().getOrNull() as? LoginClient.CustomInput ?: return null
        val forms = runCatching { client.forms }.getOrNull() ?: return null
        val index = forms.indexOfFirst { it.key == formKey }.takeIf { it >= 0 } ?: return null
        inputs.clear()
        keptSecrets.clear()
        forms[index].inputFields.forEach { field ->
            val value = stored.extras[field.key]?.takeIf { it.isNotEmpty() } ?: return@forEach
            inputs[field.key] = value
            if (field.type == LoginClient.InputField.Type.Password) keptSecrets[field.key] = value
        }
        editOf = userId
        return index
    }

    // [2026-11-28] Puts the stored current account (or none) back into the live session, after an edit's onLogin may have
    // loaded a different one there. Same step as onSmartLoginComplete's.
    private suspend fun restoreCurrentSession() {
        val id = extensionId ?: return
        val extension = extension.first { it != null }!!
        val stored = userDao.getCurrentUser(extensionType, id)
            ?.let { userDao.getUser(extensionType, id, it.userId) }?.user?.getOrNull()
        extension.getAs<LoginClient, Unit> { setLoginUser(stored) }
    }

    /**
     * [2026-11-28] THE EDIT BRANCH OF afterLogin (AccountEdit): the first returned user REPLACES the edited entry instead
     * of being added beside it. Insert first, then delete the old entry if the id changed, so the list is never without it.
     * An edited current account stays current through setCurrentUser, the write a switch makes (ExtensionLoader then
     * hydrates it); any other edit leaves the current account alone and puts it back into the live session.
     */
    private suspend fun afterEdit(editOf: String, result: Result<List<User>>) {
        val id = extensionId!!
        val replacement = result.getOrNull()?.firstOrNull()?.toEntity(extensionType, id)
        if (replacement == null) {
            restoreCurrentSession()
            afterLogin(result)
            return
        }
        val wasCurrent = userDao.getCurrentUser(extensionType, id)?.userId == editOf
        userDao.insertUsers(listOf(replacement))
        if (replacement.id != editOf) userDao.getUser(extensionType, id, editOf)?.let { userDao.deleteUser(it) }
        if (wasCurrent) userDao.setCurrentUser(replacement.toCurrentUser())
        else restoreCurrentSession()
        loading.value = false
        loadingOver.emit(Unit)
    }

    private suspend fun afterLogin(
        result: Result<List<User>>
    ) {
        // [2026-12-13] checkedUsers first: a bad result from a third-party extension (not a list, or null entries) now
        // takes this failure branch with a readable message, instead of throwing later in users.isEmpty() or toEntity,
        // uncaught in viewModelScope. July rule: a third-party extension must never crash the app.
        val users = result.checkedUsers().getOrElse {
            if (it is CancellationException) throw it
            app.throwFlow.emit(it)
            loading.value = false
            loadingOver.emit(Unit)
            return@afterLogin
        }
        if (users.isEmpty()) {
            app.messageFlow.emit(Message(app.context.getString(R.string.no_user_found)))
        } else {
            val entities = users.map { it.toEntity(extensionType, extensionId!!) }
            userDao.insertUsers(entities)
            val user = entities.first()
            userDao.setCurrentUser(user.toCurrentUser())
        }
        loading.value = false
        loadingOver.emit(Unit)
    }

    /**
     * [2026-12-13] The users an extension returned, checked before anything uses them as a List<User>.
     * The generic is erased: a WebView login's result is whatever the extension's onStop returned (WebViewRequest's
     * onStop is declared `: T?`, so even null is allowed), and an extension built against another API version can hand
     * back another type, the July "String cannot be cast" family. Unchecked, that threw a ClassCastException or NPE in
     * afterLogin, uncaught in viewModelScope. Now it is a failure with a readable message, through afterLogin's
     * existing failure path. The value is read as Any? so no cast to List happens before the check.
     * Anything unexpected thrown by the check becomes Exception(bad) with NO cause, deliberately: getFinalTitle prefers
     * the deepest cause's message, so a cause would put its raw text on the snackbar instead of this one (same fix as
     * OpenGonic Error 70, Nov 26-30). The cost is that such a report carries no original exception.
     * A failed result passes through untouched.
     */
    private fun Result<List<User>>.checkedUsers(): Result<List<User>> {
        if (isFailure) return this
        val name = extension.value?.name?.let { "$it: " } ?: ""
        val bad = "${name}The login didn't return a usable account. Try again."
        return runCatching {
            val raw: Any? = getOrNull()
            val list = raw as? List<*> ?: throw Exception(bad)
            list.map { it as? User ?: throw Exception(bad) }
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = {
                if (it is CancellationException) throw it
                Result.failure(if (it.message == bad) it else Exception(bad))
            }
        )
    }

    /**
     * What the pairing relay handed this TV (SmartLogin.pollWorker). [arl] is today's handoff; [email] and [pass] come
     * only from a phone on 2026-11-02 or later, and only when it had (or was given) the account's Deezer password.
     */
    data class SmartPairing(val arl: String?, val email: String?, val pass: String?)

    private fun Result<List<User>>.isRealUser() =
        getOrNull()?.firstOrNull()?.extras?.get("user_id").let { !it.isNullOrBlank() && it != "0" }

    /**
     * ⚠⚠ A LINKED TV SIGNS IN BY ITSELF WHEN IT CAN (2026-11-02). With email and password it runs the same login as the
     * phone's E-Mail and Password form (Deezer's onLogin "userPass" -> getArlByEmail), so it gets ITS OWN ARL and
     * session, is stored exactly like a phone signed in with that form, and renews silently with its own password
     * (DeezerApi.callApi's CSRF branch). Before this the TV only ever held a copy of the phone's ARL, and that copy
     * died when the phone's session was renewed or replaced (the Nov 1 and Nov 2 TV failures); an ARL-only session
     * cannot sign in again by itself.
     * If that sign-in fails (wrong password, or a web-login password Deezer will not take) and an ARL came too, the
     * TV falls back to today's ARL handoff. Deezer's onLogin put the failed email/password into the live session
     * before trying them, and its ARL branch keeps whatever email/password the session holds, so they are cleared
     * first (setLoginUser(null)); otherwise the stored user would carry a password that does not work. With no
     * ARL to fall back on, the stored current user is put back and the sign-in error is shown.
     * Only an ARL arriving is handled exactly as before.
     */
    fun onSmartLoginComplete(pairing: SmartPairing) = viewModelScope.launch {
        loading.value = true
        val extension = extension.first { it != null }!!
        val email = pairing.email
        val pass = pairing.pass
        val arl = pairing.arl
        if (!email.isNullOrEmpty() && !pass.isNullOrEmpty()) {
            val own = extension.getAs<LoginClient.CustomInput, List<User>> {
                onLogin("userPass", mapOf("email" to email, "pass" to pass))
            }
            if (own.isRealUser()) {
                afterLogin(own)
                return@launch
            }
            extension.getAs<LoginClient, Unit> { setLoginUser(null) }
            if (arl.isNullOrEmpty()) {
                val stored = extensionId?.let { id ->
                    userDao.getCurrentUser(extensionType, id)
                        ?.let { userDao.getUser(extensionType, id, it.userId) }?.user?.getOrNull()
                }
                extension.getAs<LoginClient, Unit> { setLoginUser(stored) }
                if (own.isFailure) afterLogin(own)
                else {
                    messageFlow.emit(Message(app.context.getString(R.string.tv_pairing_link_failed)))
                    loading.value = false
                    loadingOver.emit(Unit)
                }
                return@launch
            }
        }
        if (arl.isNullOrEmpty()) {
            // Unreachable from SmartLogin.pollWorker, which returns a pairing only with an ARL or both email and pass.
            loading.value = false
            loadingOver.emit(Unit)
            return@launch
        }
        val users = extension.getAs<LoginClient.CustomInput, List<User>> {
            onLogin("manual", mapOf("arl" to arl))
        }
        // ⚠️ A LINKED LOGIN THAT CAME BACK AS A GUEST IS NOT SAVED (2026-10-31). Deezer serves a dead ARL as user
        // "0" (DeezerApi.makeUser accepts it; see DeezerApi.hasUserId), and saving it gave the TV generic Home,
        // a refused Library and a "login required" Search. The phone now validates before posting
        // (TvPairingFragment.submitPairing), so this is the TV's own backstop.
        // onLogin has already put the guest credentials into the live session, so the stored current user (or
        // nobody) is applied again before giving up; nothing else in the app would reset it.
        // [2026-12-30] Deezer's onLogin now refuses that guest itself, with a message for the sign-in form (DeezerDeadArlException).
        // A TV keeps the message below, which says to link again.
        val userId = users.getOrNull()?.firstOrNull()?.extras?.get("user_id")
        val deadArl = generateSequence(users.exceptionOrNull()) { it.cause }.take(32).any { it is DeezerDeadArlException }
        if (deadArl || users.getOrNull()?.isNotEmpty() == true && (userId.isNullOrBlank() || userId == "0")) {
            val stored = extensionId?.let { id ->
                userDao.getCurrentUser(extensionType, id)
                    ?.let { userDao.getUser(extensionType, id, it.userId) }?.user?.getOrNull()
            }
            extension.getAs<LoginClient, Unit> { setLoginUser(stored) }
            messageFlow.emit(Message(app.context.getString(R.string.tv_pairing_link_failed)))
            loading.value = false
            loadingOver.emit(Unit)
            return@launch
        }
        afterLogin(users)
    }

    fun onWebViewStop(
        result: Result<List<User>>,
    ) = viewModelScope.launch {
        val extension = extension.first { it != null }!!
        val users = runCatching { result.getOrElse { throw it.toAppException(extension) } }
        afterLogin(users)
    }

    val inputs = mutableMapOf<String, String?>()
    fun onCustomTextInputSubmit(form: LoginClient.Form) = viewModelScope.launch {
        loading.value = true
        val extension = extension.first { it != null }!!
        val editOf = editOf
        // [2026-11-28] An edit sends the edited account's id too (AccountEdit.GLADIX_EDIT_OF); a normal login is unchanged.
        val data = if (editOf == null) inputs.toMap() else inputs.toMap() + (AccountEdit.GLADIX_EDIT_OF to editOf)
        val users = extension.getAs<LoginClient.CustomInput, List<User>> {
            onLogin(form.key, data)
        }
        if (editOf != null) afterEdit(editOf, users) else afterLogin(users)
    }

    init {
        // ⚠⚠ THE LOGIN UI IS A CAPABILITY CHECK, SO AN EXTENSION THAT CANNOT BE INJECTED
        // CANNOT BE LOGGED INTO. Both reads below go through Injectable.value(), which runs the
        // extension's injection block and returns Result.failure if ANY injection throws. When that
        // happens `extension.get { }` yields null, totalClients falls to 0, and the user is told
        // "Login is not supported in <ext>" - the one message that is certainly false, on the one
        // screen that could have fixed the state.
        // FIELD INSTANCE, build 1108 (2026-09-23): Deezer's onExtensionSelected rethrew a
        // LoginRequired that fires on every cold start before credentials hydrate, so value() failed
        // permanently and this screen refused to offer a login. Fixed at the throwing site.
        // ⚠️ THE STRUCTURAL SMELL, NAMED SO IT IS RECOGNISED NEXT TIME: a state that can
        // only be cleared by an action whose AVAILABILITY DEPENDS ON THAT STATE. Deezer's refusal
        // latch is cleared only by setLoginUser, reachable only by logging in, gated by this check.
        // ⚠️ [CORRECTED 2026-09-23] NOT HARDENED IN THE INCIDENT PASS - RIGHT CALL, WRONG
        // REASON, AND THE WRONG REASON IS KEPT BECAUSE IT IS THE ONE A READER WILL RE-DERIVE. It
        // was argued that bypassing injections risks a login that cannot PERSIST, because
        // setSettings would be skipped. THAT IS FALSE: a login persists HOST-SIDE. afterLogin below
        // writes the returned User - extras and all - through UserEntity.toEntity, which serialises
        // the WHOLE object to JSON into Room, and DeezerExtension.setLoginUser re-hydrates from
        // there on every process. Extension settings are not in that path at all.
        // CORROBORATED INDEPENDENTLY by the project record, which states it from the other end:
        // "ARL lives in Room DB as UserEntity.user.extras['arl'] - queried via
        // userDao.getCurrentUser(MUSIC, 'deezer'). NO SharedPreferences involved." Recorded because
        // the WRONG reason is the quotable one: left uncorrected, "do not bypass, settings would be
        // skipped" would be cited later as an established constraint. It is not one.
        //
        // ⚠⚠ THE REAL REASON TO SPLIT RATHER THAN BYPASS: THE INJECTION BLOCK IS NOT
        // HOMOGENEOUS, AND TODAY IT IS ONE LAMBDA SO ONE FAILURE DISCARDS ALL OF IT. Read
        // ExtensionLoader.injected - seven statements in a single entry:
        //   CONFIGURE  setMetadata, setMessageFlow, setGlobalSettings, setSettings,
        //              setWebViewClient - pure field assignment. No I/O, no auth, cannot
        //              meaningfully fail. A WebView login literally cannot run without the last one.
        //   ACTIVATE   onInitialize(), onExtensionSelected() - the only two that do work, and the
        //              only two that can throw. (onInitialize is an empty default on ExtensionClient.)
        // LOGIN NEEDS A CONFIGURED CLIENT, NOT AN ACTIVATED ONE. So the shape is a second accessor
        // that runs the CONFIGURE prefix and returns the client whatever ACTIVATE did - not a
        // bypass of injection, which would skip the setters a third-party login may genuinely need.
        //
        // ⚠⚠ DO NOT CLOSE IT BY CHANGING isClient<T>() GLOBALLY. It backs EVERY capability
        // check in the app and today it FAILS CLOSED - an extension whose activation failed reports
        // no capabilities, so nothing runs against it. Reporting capabilities on an unactivated
        // client would let playback paths call an extension whose onExtensionSelected never ran.
        // The surface to switch is exactly three sites: here, LoginUserListViewModel's
        // isLoginClient, and ExtensionInfoViewModel's LoginClient check. Nothing else.
        //
        // ⚠️ AND THE CHEAPER HALF IS HOST-SIDE, NOT HERE: Injectable.value() drains
        // injectionsMap only after injections, so a failed injection strands queued work forever -
        // see the note there. Draining the map regardless WOULD ALONE HAVE PREVENTED THE 1108
        // LOCKOUT (setLoginUser runs, credentials hydrate, the next value() succeeds), while this
        // split is what stops an injection failure REVOKING THE LOGIN AFFORDANCE. Complementary,
        // and the drain is the smaller one.
        //
        // ⚠⚠ THE GUARANTEE, WRITTEN OUT BECAUSE THE SPLIT WILL LATER BE READ AS PROMISING
        // A STRONGER ONE. What the split buys, exactly:
        //   GUARANTEED      an injection failure can never REMOVE THE LOGIN AFFORDANCE. The login
        //                   is offered, entered and attempted.
        //   NOT GUARANTEED  that the login SUCCEEDS. No design can promise that when an
        //                   extension's own initialisation is broken - if its onLogin depends on
        //                   state that onInitialize never set, it still fails.
        // THE DIFFERENCE IS WHERE THE FAILURE LANDS, and that is the whole value: at the point of
        // login, with that extension's own error, which a user can read and act on - instead of as
        // a capability that silently is not there, which a user can only read as "not supported".
        // ⚠️ SO DO NOT LATER RECORD THIS AS "LOGIN ALWAYS WORKS" OR TREAT A STILL-FAILING
        // LOGIN AS THE SPLIT NOT WORKING. A refused login that reaches the user IS the success
        // condition; only a missing or refusing-to-open login screen is a regression of it.
        viewModelScope.launch {
            val extension = extension.first { it != null }!!
            val totalClients = extension.get {
                listOfNotNull(
                    if (this is LoginClient.WebView) 1 else 0,
                    if (this is LoginClient.CustomInput) forms.size
                    else 0,
                ).sum()
            }.getOrNull() ?: 0
            val client = extension.instance.value().getOrNull()
            when (totalClients) {
                0 -> loginNotSupported(extension.name)
                1 -> when (client) {
                    // Only a WebView login, on a device with no WebView (2026-10-31): the screen could not
                    // inflate, so say so instead. With a WebView this opens exactly as before.
                    is LoginClient.WebView ->
                        if (app.context.hasWebView()) addFragmentFlow.emit(FragmentType.WebView)
                        else {
                            messageFlow.emit(Message(app.context.getString(R.string.not_available_on_device)))
                            loadingOver.emit(Unit)
                        }
                    is LoginClient.CustomInput -> addFragmentFlow.emit(FragmentType.CustomInput(null))
                    null -> loginNotSupported(extension.name)
                }

                else -> addFragmentFlow.emit(FragmentType.Selector)
            }
        }
    }
}