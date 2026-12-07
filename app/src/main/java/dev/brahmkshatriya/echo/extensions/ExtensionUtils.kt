package dev.brahmkshatriya.echo.extensions

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.common.settings.Settings
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import dev.brahmkshatriya.echo.extensions.exceptions.AppException.Companion.toAppExceptionChecked
import dev.brahmkshatriya.echo.extensions.exceptions.ExtensionNotFoundException
import dev.brahmkshatriya.echo.utils.ContextUtils.getSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

object ExtensionUtils {

    suspend fun <R> Extension<*>.get(
        block: suspend ExtensionClient.() -> R
    ) = runCatching {
        runCatching {
            withContext(Dispatchers.IO) { instance.value().getOrThrow().block() }
        }.getOrElse { throw it.toAppExceptionChecked(this) }
    }

    suspend inline fun <reified C, R> Extension<*>.getAs(
        crossinline block: suspend C.() -> R
    ): Result<R> = get {
        val client = this as? C
            ?: throw ClientException.NotSupported(C::class.simpleName ?: "Unknown Class")
        block(client)
    }

    suspend inline fun <reified C, R> Extension<*>.getIf(
        crossinline block: suspend C.() -> R
    ): Result<R?> = get {
        val client = this as? C
        client?.let { block(it) }
    }

    suspend fun <T> Result<T>.getOrThrow(
        throwableFlow: MutableSharedFlow<Throwable>
    ) = getOrElse {
        // Cooperative cancellation propagates instead of being reported. runCatching upstream
        // preserves the CancellationException identity in Result.failure, so this catches it here.
        if (it is CancellationException) throw it
        // ABI drift: a third-party extension built against an OLDER common interface doesn't implement the
        // current method signature, so the JVM throws an IncompatibleClassChangeError family member
        // (AbstractMethodError / NoSuchMethodError / NoSuchFieldError / IllegalAccessError) at call time. That
        // is "this outdated extension doesn't support this feature", not an app error — degrade SILENTLY
        // (return null → empty settings / no-op at the call site) instead of a snackbar + Crashlytics non-fatal.
        // Unwrap first: get() re-wraps the original as AppException.Other(cause = …). Scoped to this one family
        // so genuine bugs still surface normally.
        val cause = (it as? AppException)?.cause ?: it
        if (cause is IncompatibleClassChangeError) return@getOrElse null
        // ⚠⚠ DO NOT ADD MissingFieldException TO THE LINE ABOVE WITHOUT READING THIS.
        // It is the obvious next candidate - YTM's radio throws it on every track because ytmkt is stale
        // against a changed watchNext shape, and triage already mutes that family as third-party noise. But
        // silencing it HERE removes the report while doing nothing for playback. PlayerRadio.throwBridge is
        // what keeps the queue alive on that failure, and it is driven by the SAME exception surfacing; a
        // mute here would be acceptable only alongside a rescue, never before one. Before the bridge landed
        // (2026-09-11) that mute would have meant no report AND no rescue - strictly worse than today.
        // The matching note is at PlayerRadio.throwBridge.
        throwableFlow.emit(it)
        it.printStackTrace()
        null
    }

    // The block's return is Any? (not Unit) and discarded — runIf is fire-and-forget. An extension whose
    // method drifted to return a value (built against a divergent signature) would otherwise force a
    // `checkcast kotlin/Unit` → fatal "X cannot be cast to Unit". Any? accepts whatever it returns;
    // callers pass Unit-returning lambdas, which still conform. Fixes every runIf call site at once.
    suspend inline fun <reified C> Extension<*>.runIf(
        throwableFlow: MutableSharedFlow<Throwable>,
        crossinline block: suspend C.() -> Any?
    ) { getIf<C, Any?>(block).getOrThrow(throwableFlow) }

    suspend inline fun <reified C, R> Extension<*>.getIf(
        throwableFlow: MutableSharedFlow<Throwable>,
        crossinline block: suspend C.() -> R
    ): R? = getIf<C, R>(block).getOrThrow(throwableFlow)

    suspend fun Extension<*>.inject(
        id: String,
        throwableFlow: MutableSharedFlow<Throwable>,
        block: suspend ExtensionClient.() -> Unit
    ) = runCatching {
        instance.injectOrRun(id) { withContext(Dispatchers.IO) { block() } }
    }.getOrElse {
        throwableFlow.emit(it.toAppExceptionChecked(this))
    }

    suspend inline fun <reified T> Extension<*>.isClient() = instance.value().getOrNull() is T

    // ⚠⚠ [2026-09-13] THIS FUNCTION IS NOT THE BUG, AND A BOUNDED WAIT WAS PROPOSED ACROSS ALL
    // ~31 OF ITS CALL SITES ON A DIAGNOSIS THAT NEVER CHECKED WHAT FEEDS IT. The claim was that
    // `first { it.isNotEmpty() }` latches onto a built-ins-only list and `find` then misses the real
    // extension. IT CANNOT: `CombinedRepository`'s flow is seeded `null` as an explicit sentinel (see
    // the comment at that `stateIn`) and `ExtensionLoader.injected` maps null -> `.orEmpty()`, so the
    // FIRST non-empty emission is already the loaded set. That sentinel fix was intact the whole time.
    // ⚠️ THE REAL FAULT WAS A CALLER PASSING `""` - see `SearchViewModel.resolve`. An id that
    // matches nothing returns null here with no error, which is correct for this function and a silent
    // dead end for whoever passed it. SO IF A CALLER'S "EXTENSION NOT FOUND" LOOKS LIKE TIMING, CHECK
    // THE ID IT PASSED BEFORE CHANGING ANYTHING HERE.
    // ⚠️ The inference went from THE EXPRESSION'S SHAPE to a conclusion about ITS TRAFFIC without
    // reading the producer - the sibling of "a symbol existing is not the same as it being reachable",
    // one level up. One grep at the producer closed it.
    suspend fun <T : Extension<*>> Flow<List<T>>.getExtension(id: String?): T? {
        val list = first { it.isNotEmpty() }
        return list.find { it.id == id }
    }

    suspend fun <T : Extension<*>> Flow<List<T>>.getExtensionOrThrow(id: String?) =
        getExtension(id) ?: throw ExtensionNotFoundException(id)

    fun <T : Extension<*>> Flow<List<T>>.getExtensionFlow(id: String?): Flow<T?> {
        return map { list -> list.find { it.id == id } }
    }

    fun extensionPrefId(extensionType: String, extensionId: String) = "$extensionType-$extensionId"
    fun String.prefs(context: Context) =
        context.getSharedPreferences(this, Context.MODE_PRIVATE)!!

    fun Metadata.prefs(context: Context) = extensionPrefId(type.name, id).prefs(context)
    fun Extension<*>.prefs(context: Context) = metadata.prefs(context)

    fun getSettings(context: Context, metadata: Metadata): Settings {
        return toSettings(metadata.prefs(context))
    }

    fun getGlobalSettings(context: Context): Settings {
        return toSettings(context.getSettings())
    }

    fun toSettings(prefs: SharedPreferences) = object : Settings {
        override fun getString(key: String) = prefs.getString(key, null)
        override fun putString(key: String, value: String?) {
            prefs.edit { putString(key, value) }
        }

        override fun getInt(key: String) =
            if (prefs.contains(key)) prefs.getInt(key, 0) else null

        override fun putInt(key: String, value: Int?) {
            prefs.edit { if (value != null) putInt(key, value) else remove(key) }
        }

        override fun getBoolean(key: String) =
            if (prefs.contains(key)) prefs.getBoolean(key, false) else null

        override fun putBoolean(key: String, value: Boolean?) {
            prefs.edit { if (value != null) putBoolean(key, value) else remove(key) }
        }

        override fun getStringSet(key: String) = prefs.getStringSet(key, null)
        override fun putStringSet(key: String, value: Set<String>?) {
            prefs.edit { putStringSet(key, value) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun SharedPreferences.copyTo(dest: SharedPreferences) = dest.edit {
        all.entries.forEach { entry ->
            val value = entry.value ?: return@forEach
            val key = entry.key
            when (value) {
                is String -> putString(key, value)
                is Set<*> -> putStringSet(key, value as Set<String>)
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                is Float -> putFloat(key, value)
                is Boolean -> putBoolean(key, value)
                else -> {}
            }
        }
    }
}