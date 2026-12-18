package dev.brahmkshatriya.echo.ui.extensions

import android.content.Context
import android.content.pm.PackageManager
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.add
import androidx.fragment.app.commit
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature
import com.acsbendi.requestinspectorwebview.RequestInspectorWebViewClient
import com.google.android.material.progressindicator.LinearProgressIndicator
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.helpers.WebViewRequest
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.common.models.NetworkRequest
import dev.brahmkshatriya.echo.databinding.FragmentGenericCollapsableBinding
import dev.brahmkshatriya.echo.databinding.FragmentWebviewBinding
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.addIfNull
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.openFragment
import dev.brahmkshatriya.echo.ui.common.SnackBarHandler.Companion.createSnack
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyBackPressCallback
import dev.brahmkshatriya.echo.ui.extensions.login.LoginFragment.Companion.bind
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadAsCircle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object WebViewUtils {
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 2; Jeff Bezos) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/66.0.3359.158 Mobile Safari/537.36"

    // [2026-12-13] WebViewRequest.maxTimeout's own default getter, used when an extension's getter throws (see load).
    // Read from the interface rather than copied, so it follows :common: this object overrides nothing but what Cookie
    // requires, so maxTimeout is the interface default (15_000 ms today). It is the fallback only. An extension that
    // overrides maxTimeout keeps its own value (the Dec 10 Yandex report timed out at 600000 ms, its override). Cookie
    // because WebViewRequest is sealed: only its three sub-interfaces can be implemented here. None of the members below
    // is ever called.
    private val contractMaxTimeout = object : WebViewRequest.Cookie<Nothing> {
        override val initialUrl: NetworkRequest get() = throw UnsupportedOperationException()
        override val stopUrlRegex: Regex get() = throw UnsupportedOperationException()
        override suspend fun onStop(url: NetworkRequest, cookie: String): Nothing? = null
    }.maxTimeout

    // [2026-12-13] A required WebViewRequest member that is missing (AbstractMethodError: the extension was built
    // against a :common without it) or null. No cause, deliberately: getFinalTitle shows the deepest cause's message,
    // which would put the raw error on the snackbar. Each required read throws from its own line, so a retraced
    // stack still says which member it was.
    private fun incompatible() =
        Exception("This extension's login page isn't compatible with this version of Gladix.")

    private inline fun <R : Any> required(read: () -> R?): R =
        runCatching(read).getOrNull() ?: throw incompatible()

    @Suppress("DEPRECATION")
    @SuppressLint("SetJavaScriptEnabled")
    fun <T> FragmentActivity.configure(
        webView: WebView,
        progress: LinearProgressIndicator,
        target: WebViewRequest<T>,
        skipTimeout: Boolean,
        onComplete: suspend (Result<T>?) -> Unit,
    ): OnBackPressedCallback {
        val callback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                webView.goBack()
            }
        }
        // ⚠️ EVERY WEBVIEW START WIPES ALL WEBVIEW BROWSER DATA, SERVICE WORKERS INCLUDED (2026-11-01). The main phone's
        // web login failed instantly with net::ERR_FAILED on 1162, while the same code (unchanged since 1159), the same
        // WebView version (updated 2026-10-27) and a fresh install on another phone all worked - so by elimination what
        // differed was the browser data left by the Oct 31 login. deleteAllData + removeAllCookies did NOT clear all of it: WebView's
        // deleteAllData removes only file systems, IndexedDB and localStorage (Chromium
        // AwQuotaManagerBridge::DeleteAllDataFramework, read 2026-11-01), so the HTTP cache, Cache Storage and any
        // service worker a site registered survived every wipe. A service worker controls its site's page loads before
        // the network, which fits a failure with no load at all (inference - not observed on the device).
        // WebStorageCompat.deleteBrowsingData deletes all of it (cookies, network cache, every storage API) and the page
        // loads only once it reports done. Where the WebView lacks that feature, the old wipe plus clearCache runs.
        // Scope: WebView data only - the app's own files, cache and database are untouched. The two callers
        // (LoginFragment.WebView, every extension's web login; Hidden, extensions' background WebView requests) already
        // started cookie- and storage-clean, and nothing else in the app reads WebView data.
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().run {
            removeAllCookies(null)
            flush()
        }
        webView.clearCache(true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = USER_AGENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                isAlgorithmicDarkeningAllowed = true
        }
        fun start() {
            runCatching {
                webView.load(lifecycleScope, progress, callback, target, skipTimeout, onComplete)
            }.getOrElse {
                lifecycleScope.launch {
                    webView.stop(callback)
                    onComplete(Result.failure(it))
                }
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA))
            WebStorageCompat.deleteBrowsingData(WebStorage.getInstance()) { start() } // done callback on the UI thread
        else start()
        return callback
    }

    private fun <T> WebView.load(
        scope: CoroutineScope,
        progress: LinearProgressIndicator,
        callback: OnBackPressedCallback,
        target: WebViewRequest<T>,
        skipTimeout: Boolean,
        onComplete: suspend (Result<T>?) -> Unit,
    ) {
        // [2026-12-13] EVERY MEMBER OF THE EXTENSION'S REQUEST IS READ HERE, ONCE, EACH THROUGH runCatching, and the
        // WebView callbacks below use only these locals. July rule: a third-party extension must never crash the app.
        // An interface member with no body that was added to :common after an extension was built throws
        // AbstractMethodError (an Error, so only a Throwable catch stops it) when called on that extension. Members with
        // a body are real default methods and are inherited (see common/build.gradle.kts). The Aug ABI check
        // (checkKotlinAbi) catches only changes to our own dump, such as a removal; it cannot see an extension built
        // against another :common. Crashlytics, build 1201, FATAL: VK Music's Evaluate request had no
        // javascriptToEvaluateOnPageStart. The read was in onPageStarted, on the WebView thread outside every guard, so
        // the app crashed. That member has existed in this tree since WebViewRequest was added (17e4a235, 2025-05-25),
        // so VK was built against a :common from outside this history.
        // Required members fail the load here: incompatible() goes to configure's runCatching, which stops the WebView
        // and completes with the failure, the existing failure path. Optional members fall back: interceptUrlRegex to
        // null (keep every request, as the intercept check already does for null), maxTimeout to the interface's own
        // default getter (contractMaxTimeout, read from :common, not copied), javascriptToEvaluateOnPageStart to null (nothing runs on page start). onStop is called inside the
        // result runCatching, so it cannot crash. Same pattern as the dontCache read further down.
        val stopRegex = required { target.stopUrlRegex }
        val initialUrl = required { target.initialUrl }
        val jsToEvaluate =
            if (target is WebViewRequest.Evaluate) required { target.javascriptToEvaluate } else null
        val jsOnPageStart = if (target is WebViewRequest.Evaluate)
            runCatching { target.javascriptToEvaluateOnPageStart }.getOrNull() else null
        val interceptRegex = if (target is WebViewRequest.Headers)
            runCatching<Regex?> { target.interceptUrlRegex }.getOrNull() else null
        val timeout = runCatching { target.maxTimeout }.getOrDefault(contractMaxTimeout)
        val bridge = Bridge()
        val requests = mutableListOf<NetworkRequest>()
        val timeoutJob = if (!skipTimeout) scope.launch {
            delay(timeout)
            onComplete(
                Result.failure(
                    Exception(
                        "WebView request timed out after $timeout ms\nParsed Links:\n" +
                                requests.joinToString("\n") { it.url }
                    )
                )
            )
        } else null
        webViewClient = object : RequestInspectorWebViewClient(this@load) {
            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                callback.isEnabled = canGoBack()
            }

            var done = false
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                progress.show()
                if (done) return
                if (target !is WebViewRequest.Evaluate) return
                jsOnPageStart?.let { js ->
                    scope.launch {
                        runCatching { evalJS(null, js) }.onFailure {
                            stop(callback)
                            onComplete(Result.failure(it))
                        }
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progress.hide()
            }

            val mutex = Mutex()
            fun intercept(request: NetworkRequest) {
                if (target is WebViewRequest.Headers) {
                    if (interceptRegex == null || interceptRegex.matches(request.url)) {
                        requests.add(request)
                    }
                }
                if (stopRegex.find(request.url) == null) return
                timeoutJob?.cancel()
                scope.launch(Dispatchers.IO) {
                    mutex.withLock {
                        if (done) return@withLock
                        done = true
                        onComplete(null)
                        val result = runCatching {
                            val headerRes = if (target is WebViewRequest.Headers)
                                target.onStop(requests)
                            else null
                            val cookieRes = if (target is WebViewRequest.Cookie) {
                                val cookie =
                                    CookieManager.getInstance().getCookie(request.url) ?: ""
                                target.onStop(request, cookie)
                            } else null
                            val evalRes = if (target is WebViewRequest.Evaluate)
                                target.onStop(
                                    request,
                                    evalJS(bridge, jsToEvaluate ?: throw incompatible())
                                )
                            else null
                            // [2026-12-13] Was `headerRes!!`. Every WebViewRequest onStop is declared `: T?`, so null is
                            // allowed, and the `!!` turned it into an NPE (Crashlytics, build 1201: VK Music's web login,
                            // "...getClass() on a null object reference" at this line). July rule: a third-party extension
                            // must never crash the app, and the user should get a message they can read. Still inside the
                            // runCatching, so it fails the request the same way and still reports. Covers both configure
                            // callers (LoginFragment's WebView login and the extension WebView request below).
                            evalRes ?: cookieRes ?: headerRes
                                ?: throw Exception("The login page finished without returning any data. Try again.")
                        }
                        stop(callback)
                        onComplete(result)
                    }
                }
            }

            override fun shouldInterceptRequest(
                view: WebView, webViewRequest: com.acsbendi.requestinspectorwebview.WebViewRequest,
            ): WebResourceResponse? {
                intercept(
                    webViewRequest.run {
                        NetworkRequest(
                            NetworkRequest.Method.valueOf(method),
                            url,
                            headers,
                            body.encodeToByteArray()
                        )
                    }
                )
                return null
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?,
            ): Boolean {
                request?.run {
                    val headers = requestHeaders?.toMutableMap() ?: mutableMapOf()
                    val cookie = CookieManager.getInstance().getCookie(url.toString())
                    if (cookie != null) headers["Cookie"] = cookie
                    intercept(NetworkRequest(url.toString(), headers))
                }
                return false
            }
        }

        addJavascriptInterface(bridge, "bridge")
        settings.cacheMode =
            if (runCatching { target.dontCache }.getOrNull() == true) WebSettings.LOAD_NO_CACHE
            else WebSettings.LOAD_DEFAULT
        initialUrl.run {
            settings.userAgentString = lowerCaseHeaders["user-agent"] ?: settings.userAgentString
            loadUrl(url, headers)
        }
    }

    suspend fun WebView.evalJS(bridge: Bridge?, js: String) = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine {
            bridge?.onResult = it::resume
            bridge?.onError = it::resumeWithException
            val asyncFunction = if (js.startsWith("async function")) js
            else if (js.startsWith("function")) "async $js"
            else {
                it.resumeWithException(Exception("Invalid JS function, must start with async or function"))
                return@suspendCancellableCoroutine
            }
            val newJs = """
            (function() {
                try {
                    const fun = $asyncFunction;
                    fun().then((result) => {
                        bridge.putJsResult(result);
                    }).catch((error) => {
                        bridge.putJsError(error.message || error.toString());
                    });
                } catch (error) {
                    bridge.putJsError(error.message || error.toString());
                }
            })()
            """.trimIndent()
            evaluateJavascript(newJs, null)

            it.invokeOnCancellation {
                evaluateJavascript("javascript:window.stop();", null)
            }
        }
    }

    suspend fun WebView.stop(
        callback: OnBackPressedCallback,
    ) = withContext(Dispatchers.Main) {
        loadUrl("about:blank")
        callback.isEnabled = false
    }

    @Suppress("unused")
    class Bridge {
        var onError: ((Throwable) -> Unit)? = null
        var onResult: ((String?) -> Unit)? = null

        @JavascriptInterface
        fun putJsResult(result: String?) {
            onResult?.invoke(result)
        }

        @JavascriptInterface
        fun putJsError(error: String?) {
            onError?.invoke(Exception(error ?: "Unknown JavaScript error"))
        }
    }

    fun FragmentActivity.onWebViewIntent(
        intent: Intent,
    ) {
        val id = intent.getIntExtra("webViewRequest", -1)
        if (id == -1) return
        val extensionLoader by inject<ExtensionLoader>()
        val webViewClient = extensionLoader.webViewClientFactory
        val wrapper = webViewClient.requests[id] ?: return
        // ⚠️ NO WEBVIEW ON THIS DEVICE (2026-10-31): inflating fragment_webview would fail, and the extension is
        // suspended in WebViewClientFactory.await until a response arrives. Answer it with a failure - so it
        // gets an error instead of waiting forever - and say so. Devices with a WebView are unchanged.
        if (!hasWebView()) {
            createSnack(getString(R.string.not_available_on_device))
            lifecycleScope.launch {
                webViewClient.responseFlow.emit(
                    wrapper to Result.failure(Exception(getString(R.string.not_available_on_device)))
                )
            }
            return
        }
        createSnack(Message(getString(R.string.opening_webview_x, wrapper.reason)))
        if (wrapper.showWebView) openFragment<WithAppbar>(null, getBundle(id))
        else supportFragmentManager.commit {
            add<Hidden>(R.id.hiddenWebViewContainer, null, getBundle(id))
        }
    }

    // The documented capability check for android.webkit (PackageManager.FEATURE_WEBVIEW).
    fun Context.hasWebView() = packageManager.hasSystemFeature(PackageManager.FEATURE_WEBVIEW)

    private fun getBundle(id: Int) = Bundle().apply {
        putInt("webViewRequest", id)
    }

    class Hidden : Fragment(R.layout.fragment_webview) {
        private val vm by activityViewModel<ExtensionsViewModel>()
        private val webViewClient by lazy { vm.extensionLoader.webViewClientFactory }
        private val wrapper by lazy {
            val id = requireArguments().getInt("webViewRequest")
            webViewClient.requests[id]
        }
        private val shouldRemove by lazy {
            requireArguments().getBoolean("hidden", true)
        }

        private fun removeSelf() {
            if (shouldRemove) parentFragmentManager.commit(true) { remove(this@Hidden) }
            else parentFragment?.parentFragmentManager?.popBackStack()
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            val binding = FragmentWebviewBinding.bind(view)
            val wrapper = wrapper ?: run {
                removeSelf()
                return
            }
            val callback = requireActivity().configure(
                binding.webview,
                binding.progress,
                wrapper.request,
                false
            ) {
                webViewClient.responseFlow.emit(wrapper to it)
                if (it == null) runCatching { removeSelf() }
            }
            if (!shouldRemove) {
                requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, callback)
                applyBackPressCallback()
            }
        }
    }

    class WithAppbar : Fragment(R.layout.fragment_generic_collapsable) {
        private val vm by activityViewModel<ExtensionsViewModel>()
        private val webViewClient by lazy { vm.extensionLoader.webViewClientFactory }
        private val wrapper by lazy {
            val id = requireArguments().getInt("webViewRequest")
            webViewClient.requests[id] ?: throw IllegalStateException("Invalid webview request")
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            val binding = FragmentGenericCollapsableBinding.bind(view)
            binding.bind(this)
            binding.toolBar.title = wrapper.extension.name
            wrapper.extension.icon.loadAsCircle(
                binding.extensionIcon, R.drawable.ic_extension_32dp
            ) {
                binding.extensionIcon.setImageDrawable(it)
            }
            addIfNull<Hidden>(R.id.genericFragmentContainer, "webview", arguments?.apply {
                putBoolean("hidden", false)
            })
        }
    }
}

