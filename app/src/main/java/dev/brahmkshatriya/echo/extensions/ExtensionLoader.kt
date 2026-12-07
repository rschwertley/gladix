package dev.brahmkshatriya.echo.extensions

import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import dev.brahmkshatriya.echo.BuildConfig
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.LyricsExtension
import dev.brahmkshatriya.echo.common.MiscExtension
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.TrackerExtension
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.LoginClient
import dev.brahmkshatriya.echo.common.helpers.Injectable
import dev.brahmkshatriya.echo.common.helpers.WebViewClient
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.extensions.db.models.ExtensionEntity
import dev.brahmkshatriya.echo.common.models.ImportType
import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.common.providers.GlobalSettingsProvider
import dev.brahmkshatriya.echo.common.providers.LyricsExtensionsProvider
import dev.brahmkshatriya.echo.common.providers.MessageFlowProvider
import dev.brahmkshatriya.echo.common.providers.MetadataProvider
import dev.brahmkshatriya.echo.common.providers.MiscExtensionsProvider
import dev.brahmkshatriya.echo.common.providers.MusicExtensionsProvider
import dev.brahmkshatriya.echo.common.providers.NetworkConnectionProvider
import dev.brahmkshatriya.echo.common.providers.TrackerExtensionsProvider
import dev.brahmkshatriya.echo.common.providers.WebViewClientProvider
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.utils.CrashKeys
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.get
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getOrThrow
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.inject
import dev.brahmkshatriya.echo.extensions.builtin.offline.OfflineExtension
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension
import dev.brahmkshatriya.echo.extensions.cache.Cached
import dev.brahmkshatriya.echo.extension.DeezerExtension
import dev.brahmkshatriya.echo.extension.DeezerSession
import dev.brahmkshatriya.echo.extensions.db.ExtensionDatabase
import dev.brahmkshatriya.echo.extensions.db.models.CurrentUser
import dev.brahmkshatriya.echo.extensions.db.models.UserEntity.Companion.toEntity
import dev.brahmkshatriya.echo.extensions.exceptions.AppException.Companion.toAppExceptionChecked
import dev.brahmkshatriya.echo.extensions.exceptions.RequiredExtensionsMissingException
import dev.brahmkshatriya.echo.extensions.repo.CombinedRepository
import dev.brahmkshatriya.echo.extensions.repo.ExtensionParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

@OptIn(UnstableApi::class)
class ExtensionLoader(
    val app: App,
    val cache: SimpleCache,
) {
    val parser = ExtensionParser(app.context)

    // Same background safety net as App.scope: route UNCAUGHT failures of coroutines launched on this scope
    // (eager injection, extension selection, network-triggered token work, etc.) to app.throwFlow so they
    // degrade to the standard non-fatal instead of crashing. CancellationException never reaches the handler
    // (guarded anyway); scope.launch bridges to the suspend emit (SupervisorJob keeps the scope alive after a
    // child fails); runCatching keeps a recording failure from re-crashing. See App.exceptionHandler.
    // The `: CoroutineExceptionHandler` annotation is LOAD-BEARING, not style. Without it the property's
    // type must be inferred from the initializer, whose lambda body references `scope`, whose type is
    // inferred from an expression containing this handler — a cycle the compiler reports as "Type checking
    // has run into a recursive problem", pointing at the SCOPE line rather than the annotation that was
    // removed. All four handlers (App, ExtensionLoader, PlayerService, Downloader) carry this note.
    private val exceptionHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        runCatching { scope.launch { app.throwFlow.emit(throwable) } }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    val db = ExtensionDatabase.create(app.context)

    // [2026-12-06] The one write that turns an extension on or off: the Extensions switch (ExtensionsViewModel) and
    // ExtensionCrashGuard both use it, so the two can never write differently.
    suspend fun setExtensionEnabled(type: ExtensionType, id: String, enabled: Boolean) =
        db.extensionDao().setExtension(ExtensionEntity(id, type, enabled))

    private var permGrantedFlow = false
    fun setPermGranted() {
        if (permGrantedFlow) return
        permGrantedFlow = true
        val id = current.value?.id
        if (id == OfflineExtension.metadata.id || id == UnifiedExtension.metadata.id) {
            current.value = null
            scope.launch {
                delay(1)
                setCurrentExtension()
            }
        }
    }

    val unified = lazy { UnifiedExtension(app, cache) }
    val fileIgnoreFlow = MutableSharedFlow<File?>()

    /**
     * [2026-12-05] Deezer songs liked (first) and unliked (second) elsewhere, emitted by the onLikedChanged hook below AFTER it has
     * rewritten their cached states. PlayerService collects it to fix the hearts of songs already in the queue, which the cache write
     * cannot reach: a queue item keeps the heart it was resolved with. Measured on device (1195): a restored queue song resolved from
     * the stale cache before the launch check finished, and kept an empty heart through Next and Previous.
     * No replay: an emission with no service running needs none, as the queue is built after it and resolves from the cache already
     * rewritten. A replay could also undo a heart tap made since.
     */
    val deezerLikedChanges = MutableSharedFlow<Pair<Set<String>, Set<String>>>(extraBufferCapacity = 8)

    // [2026-12-05] One song from the hook: its cached state, and the LIKED-SYNC line (approved 2026-12-05). Read with loadTrack's
    // GladixPlayback lines: cache=hit stamped after that id's "loadTrack result" is the 1195 race (the queue update fixes it);
    // cache=miss means nothing was cached under deezer + this id (another release's id, or played through Unified).
    private suspend fun syncLiked(id: String, liked: Boolean) {
        val outcome = Cached.setTrackLiked(app, DEEZER_ID, id, liked, alsoSaved = true)
        Log.d("GladixPlayback", "LIKED-SYNC id=$id liked=$liked cache=$outcome")
    }
    private val repository = CombinedRepository(
        scope, app.context, fileIgnoreFlow, parser,
        // ⚠️ THE ONLY PLACE THE BUILT-IN DEEZER'S DISPLAYED METADATA IS SET.
        // deezer-extension/gradle.properties and ext/build.gradle.kts look like they define it and do
        // NOT: the ext build re-declares its own locals and writes them into a shadowJar MANIFEST.MF,
        // which only matters for a standalone jar. A built-in is constructed directly, so these
        // values are what the extension info screen and every error header show.
        // ⚠️ ATTRIBUTION RETAINED AND THE MODIFICATION STATED, WHICH IS A
        // LICENCE REQUIREMENT, NOT A COURTESY. Upstream (LuftVerbot/echo-deezer-extension) is under
        // the Unabandon Public License, which incorporates GPLv3 in full - so a modified copy must
        // keep the original notices AND carry a prominent statement that it was changed. The author
        // string is where that statement is visible to a user; upstream's own metadata says
        // extAuthor=Luftnos with extAuthorUrl=github.com/LuftVerbot, and both halves are kept.
        Metadata(
            className = "dev.brahmkshatriya.echo.extension.DeezerExtension",
            path = "",
            importType = ImportType.BuiltIn,
            type = ExtensionType.MUSIC,
            // UNCHANGED DELIBERATELY: the id keys the settings prefs file (MUSIC-deezer), the
            // UserEntity/CurrentUser login rows, the ExtensionEntity enable flag, every cached
            // MediaState (mediaStateId) and every persisted queue entry - changing it signs the user
            // out, resets their settings and orphans the saved queue.
            id = "deezer",
            name = "Deezer",
            // Tracks the app build this is shipped in (versionCode = gitCount, app/build.gradle.kts),
            // so it needs no hand editing and a report names the build it came from. Nothing parses
            // it: the only comparison anywhere is a plain string inequality against a GitHub release
            // tag, and that is unreachable while updateUrl is null.
            version = "1.0-gladix.${BuildConfig.VERSION_CODE}",
            description = "Deezer extension for Gladix, based on Luftnos's Echo extension.",
            author = "Luftnos (LuftVerbot), modified for Gladix by rschwertley",
            authorUrl = "https://github.com/LuftVerbot",
            icon = "https://cdn-files.dzcdn.net/img/common/og-deezer-logo.png".toImageHolder(),
            // Display-only, and it points at OUR source because this is the modified work - UPL
            // clauses 2-3 require the source of a derivative to be publicly identifiable.
            repoUrl = "https://github.com/rschwertley/gladix",
            // UNCHANGED DELIBERATELY: null is what makes ExtensionsViewModel.getExtensionUpdate
            // return early. Pointing it at upstream's releases would compare this version string
            // against their tag name, never match, and offer their build as an update - replacing
            // the modified built-in on every check.
            updateUrl = null,
            preservedPackages = emptyList(),
            isEnabled = true,
        // [2026-12-05] The liked-list size for Crashlytics (deezer_liked_count); see DeezerExtension.onLikedCount.
        // [2026-12-05] And songs liked or unliked elsewhere since the last launch, so a heart cached here does not stay stale
        // (DeezerExtension.onLikedChanged). Cached.setTrackLiked writes only songs already cached, one at a time, off the caller, and
        // isSaved with isLiked (alsoSaved): for a Deezer song both are Loved Tracks.
        // [2026-12-05] Then songs already in the queue, through deezerLikedChanges (PlayerService.syncLikedInQueue).
        ) to lazy {
            DeezerExtension().also { deezer ->
                deezer.onLikedCount = CrashKeys::onDeezerLikedCount
                deezer.onLikedChanged = { added, removed ->
                    scope.launch {
                        added.forEach { syncLiked(it, true) }
                        removed.forEach { syncLiked(it, false) }
                        // After the cache writes, so a queue song resolved from here on reads the new state too.
                        deezerLikedChanges.emit(added to removed)
                    }
                }
            }
        },
        UnifiedExtension.metadata to unified,
        OfflineExtension.metadata to lazy { OfflineExtension(app.context) },
//        TestExtension.metadata to lazy { TestExtension() },
    )

    private val settings = app.settings
    val priorityMap = ExtensionType.entries.associateWith {
        val key = it.priorityKey()
        val list = settings.getString(key, null).orEmpty().split(',')
        MutableStateFlow(list)
    }

    val current = MutableStateFlow<MusicExtension?>(null)
    private fun setCurrentExtension() {
        val last = settings.getString(LAST_EXTENSION_KEY, null)
        val list = music.value
        val extension = list.find { it.id == last && it.isEnabled }
            ?: list.firstOrNull { it.isEnabled }
            ?: return
        setupMusicExtension(extension, false)
    }

    fun setupMusicExtension(extension: MusicExtension, manual: Boolean) {
        if (manual) settings.edit { putString(LAST_EXTENSION_KEY, extension.id) }
        CrashKeys.onExtensionSwitch(extension.id)   // switch counter + current_extension_id (once per switch)
        current.value = extension
        // ⚠⚠ OPEN ITEM (found 2026-09-22, UNRELATED TO ANYTHING THAT SENT YOU HERE):
        // onExtensionSelected() RUNS TWICE ON A FRESH EXTENSION. ExtensionUtils.get is
        // `instance.value().getOrThrow().block()`, and Injectable.value() runs the INJECTION LIST
        // first - which already contains onExtensionSelected() (see `injected` below, the last entry
        // in the block). So value() invokes it, and then `.block()` invokes it again.
        // It is only this pairing: onExtensionSelected is the sole member of the injection list that
        // is also passed as a `get` block anywhere.
        // PRE-EXISTING and not known to be harmful - the implementations seen so far are idempotent
        // (Deezer's re-runs handleArlExpiration, which is a no-op once the ARL is fresh). NOT
        // measured, and NOT a licence to assume the next extension's is: a third-party
        // onExtensionSelected doing real work would do it twice on every cold selection.
        // Recorded here rather than left in the thread it surfaced in, which was about cancellation
        // shapes and would have buried it.
        scope.launch {
            extension.get { onExtensionSelected() }.getOrThrow(app.throwFlow)
        }
    }

    private val injected = repository.flow.map { list ->
        list?.groupBy { it.getOrNull()?.first?.run { type to id } }?.map { entry ->
            entry.value.minBy { it.getOrNull()?.first?.importType?.ordinal ?: Int.MAX_VALUE }
        }.orEmpty()
    }.combine(db.extensionEnabledFlow) { list, enabledList ->
        val enabledMap = enabledList.associate { (it.type to it.id) to it.enabled }
        list.map { result ->
            result.mapCatching { (metadata, injectable) ->
                val key = metadata.run { type to id }
                val isEnabled = enabledMap[key] ?: metadata.isEnabled
                metadata.copy(isEnabled = isEnabled) to injectable
            }
        }
    }.map { list ->
        list.map { result ->
            result.map {
                it.first to it.second.injected(it.first)
            }
        }
    }.combine(db.currentUsersFlow) { list, users ->
        list.onEach { result ->
            scope.launch(Dispatchers.IO) {
                val (metadata, injectable) = result.getOrNull() ?: return@launch
                // ⚠⚠ THE INNER runCatching IS LOAD-BEARING AND IS NOT A DUPLICATE OF THE
                // OUTER ONE - THEY CATCH FAILURES FROM TWO DIFFERENT MOMENTS. injectOrRun either
                // RUNS this block now (when the client is already constructed) or QUEUES it to run
                // later, inside Injectable.value(). The outer runCatching only ever sees the first
                // case; a failure of the QUEUED run happens on someone else's call stack entirely.
                // ⚠️ AND Injectable DELIBERATELY DOES NOT REPORT IT. Its drain isolates a
                // failing entry so one bad injection cannot revoke an extension's capabilities, but
                // it has no flow to report through and cannot be given one without changing
                // :common's ABI. So THIS is the reporting site for setLoginUser, on both paths.
                // Without it a failed credential hydration is silent: the extension looks healthy
                // and every call that needs credentials fails somewhere far away.
                // ⚠️ ANY FUTURE injectOrRun CALLER MUST DO THE SAME. The contract is: the
                // queuing caller owns reporting, because only it knows what the block was for.
                runCatching {
                    injectable.injectOrRun("user") {
                        if (this !is LoginClient) return@injectOrRun
                        runCatching {
                            val newCurr = users.getUser(metadata)
                            val user = newCurr?.let { db.getUser(it) }
                            setLoginUser(user)
                            // Here because this is the delivery that hydrates a real session: see DeezerExtension.warmLiked.
                            if (this is DeezerExtension) warmLiked()
                            // [2026-11-11] OpenGonic ONLY, by id. This block runs on every cold start, and
                            // getCurrentUser can be a network call (Deezer's is api.makeUser): the 1108 lockout
                            // is why nothing that may hit the network goes on this path for an extension whose
                            // getCurrentUser we have not read. OpenGonic's is ours and needed (its saved logins
                            // predate its server labels). Deezer saves a renewed login itself (onUserRenewed below).
                            else if (user != null && metadata.id == OPENGONIC_ID) {
                                val client = this
                                scope.launch { relabelStoredUser(metadata, client, user.id) }
                            }
                        }.onFailure { e ->
                            if (e is CancellationException) throw e
                            app.throwFlow.emit(e.toAppExceptionChecked(metadata))
                        }
                    }
                }.onFailure {
                    app.throwFlow.emit(it.toAppExceptionChecked(metadata))
                }
            }
        }
    }

    /**
     * Refreshes how a saved login is shown (name, subtitle, cover) from the extension's
     * getCurrentUser, after setLoginUser. For logins saved before an extension changed its labels,
     * e.g. OpenGonic now naming accounts by server, so they show the new label without logging in
     * again.
     * Same rules as the Deezer renewal below: ONLY over the account that is still current, and it
     * writes UserEntity only, which currentUsersFlow doesn't observe, so it doesn't re-run
     * setLoginUser or reload anything.
     * Extras are MERGED, never replaced: every stored key keeps its stored value (a password, API
     * key or token is never dropped or overwritten); keys only getCurrentUser has are added
     * (OpenGonic's "username", now that its name is the server's). A null subtitle or cover keeps
     * the stored one. Nothing is written when nothing changes, and any failure is ignored, as
     * this is only the label.
     */
    // [2026-11-11] The database steps are inside the catch too: a failure there would otherwise reach this scope's
    // handler and show as an error snackbar, for a label.
    private suspend fun relabelStoredUser(metadata: Metadata, client: LoginClient, userId: String) {
        try {
            relabel(metadata, client, userId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    private suspend fun relabel(metadata: Metadata, client: LoginClient, userId: String) {
        val fresh = client.getCurrentUser() ?: return
        if (fresh.id != userId) return
        val dao = db.userDao()
        if (dao.getCurrentUser(metadata.type, metadata.id)?.userId != userId) return
        // Re-read: the stored login may have changed while getCurrentUser ran
        val stored = dao.getUser(metadata.type, metadata.id, userId)?.user?.getOrNull() ?: return
        val merged = stored.copy(
            name = fresh.name,
            subtitle = fresh.subtitle ?: stored.subtitle,
            cover = fresh.cover ?: stored.cover,
            extras = fresh.extras + stored.extras,
        )
        if (merged == stored) return
        dao.insertUsers(listOf(merged.toEntity(metadata.type, metadata.id)))
    }

    val webViewClientFactory = WebViewClientFactory(app.context)
    private fun createWebClient(metadata: Metadata): WebViewClient {
        if (metadata.type != ExtensionType.MUSIC)
            throw Exception("Webview client is not available for ${metadata.type} Extensions")
        return webViewClientFactory.createFor(metadata)
    }

    private fun Lazy<ExtensionClient>.injected(
        metadata: Metadata,
    ) = Injectable(::value, mutableListOf({
        if (this is MetadataProvider) setMetadata(metadata)
        if (this is MessageFlowProvider) setMessageFlow(app.messageFlow)
        if (this is GlobalSettingsProvider)
            setGlobalSettings(ExtensionUtils.getGlobalSettings(app.context))
        setSettings(ExtensionUtils.getSettings(app.context, metadata))
        if (this is WebViewClientProvider) setWebViewClient(createWebClient(metadata))
        onInitialize()
        onExtensionSelected()
    }))

    private fun <T : Extension<*>> mapped(
        type: ExtensionType, transform: (Metadata, Injectable<ExtensionClient>) -> T,
    ) = injected.map { list ->
        list.mapNotNull {
            val (meta, injectable) = it.getOrNull() ?: return@mapNotNull null
            if (meta.type != type) return@mapNotNull null
            transform(meta, injectable)
        }
    }.combine(priorityMap[type]!!) { list, _ ->
        list.sorted(type) { it.id }
    }.stateIn(scope, SharingStarted.Lazily, emptyList())

    val music = mapped(ExtensionType.MUSIC) { m, i -> MusicExtension(m, i) }
    val tracker = mapped(ExtensionType.TRACKER) { m, i -> TrackerExtension(m, i.casted()) }
    val lyrics = mapped(ExtensionType.LYRICS) { m, i -> LyricsExtension(m, i.casted()) }
    val misc = mapped(ExtensionType.MISC) { m, i -> MiscExtension(m, i) }
    val all = combine(music, tracker, lyrics, misc) { music, tracker, lyrics, misc ->
        music + tracker + lyrics + misc
    }.stateIn(scope, SharingStarted.Lazily, emptyList())

    val isLoaded = repository.flow
        .map { it != null }
        .stateIn(scope, SharingStarted.Lazily, false)

    init {
        scope.launch {
            all.collect { list ->
                list.forEach {
                    if (!it.isEnabled) return@forEach
                    it.inject("providers", app.throwFlow) { injectProviders(this, it.id) }
                }
            }
        }
        scope.launch {
            music.collectLatest { setCurrentExtension() }
        }
        // ⚠️ A RENEWED DEEZER LOGIN IS SAVED OVER THE STORED USER (2026-10-31). See
        // DeezerSession.onUserRenewed for why: without it the stored ARL went stale after a silent re-login,
        // and TV pairing sent that dead ARL. Launch only, never block or throw: the callback runs inside
        // callApi, which can be inside onExtensionSelected's injection (the 1108 lockout path).
        // ONLY OVER THE SAME ACCOUNT that is current, so a late renewal can never re-add a logged-out user or
        // overwrite a different one. It writes UserEntity only: currentUsersFlow observes CurrentUser, so this
        // does not re-run setLoginUser or reload any feed.
        DeezerSession.getInstance().onUserRenewed = { user ->
            scope.launch {
                val dao = db.userDao()
                val current = dao.getCurrentUser(ExtensionType.MUSIC, "deezer") ?: return@launch
                if (current.userId != user.id) return@launch
                dao.insertUsers(listOf(user.toEntity(ExtensionType.MUSIC, "deezer")))
            }
        }
        scope.launch {
            app.networkFlow.combine(all) { a, b -> a to b }.collect { (conn, all) ->
                all.forEach {
                    if (!it.isEnabled) return@forEach
                    it.inject("network", app.throwFlow) {
                        if (this !is NetworkConnectionProvider) return@inject
                        setNetworkConnection(conn)
                    }
                }
            }
        }
    }

    private fun <T> List<T>.sorted(type: ExtensionType, id: (T) -> String): List<T> {
        val priority = priorityMap[type]!!.value
        return sortedBy { priority.indexOf(id(it)) }
    }

    fun getFlow(type: ExtensionType) = when (type) {
        ExtensionType.MUSIC -> music
        ExtensionType.TRACKER -> tracker
        ExtensionType.LYRICS -> lyrics
        ExtensionType.MISC -> misc
    }

    private fun injectProviders(client: ExtensionClient, selfId: String) {
        (client as? MusicExtensionsProvider)?.run {
            // Never hand a music extension our built-in aggregator (Unified) or its own id: a
            // third-party aggregator (e.g. "Combine") given Unified forms a Unified<->aggregator
            // feed cycle (each aggregates the other) -> unbounded recursion -> StackOverflow. Dropping
            // selfId also blocks a third-party aggregator that would self-include. This is the single
            // distribution chokepoint, so no provider (present or future) can receive a cycle source.
            val sources = music.value.filter { it.id != selfId && it.id != UnifiedExtension.UNIFIED_ID }
            inject(requiredMusicExtensions, sources) { setMusicExtensions(it) }
        }
        (client as? TrackerExtensionsProvider)?.run {
            inject(requiredTrackerExtensions, tracker.value) { setTrackerExtensions(it) }
        }
        (client as? LyricsExtensionsProvider)?.run {
            inject(requiredLyricsExtensions, lyrics.value) { setLyricsExtensions(it) }
        }
        (client as? MiscExtensionsProvider)?.run {
            inject(requiredMiscExtensions, misc.value) { setMiscExtensions(it) }
        }
    }

    companion object {
        private fun <T, R : Extension<*>> T.inject(
            required: List<String>,
            extensions: List<R>,
            set: T.(List<R>) -> Unit,
        ) {
            if (required.isEmpty()) set(extensions)
            else {
                val filtered = extensions.filter { it.metadata.id in required }
                if (filtered.size == required.size) set(filtered)
                else throw RequiredExtensionsMissingException(required)
            }
        }

        fun List<CurrentUser>.getUser(ext: Metadata): CurrentUser? {
            val curr = find { it.type == ext.type && it.extId == ext.id }
            return curr
        }

        fun ExtensionType.priorityKey() = "priority_${this.feature}"

        const val LAST_EXTENSION_KEY = "last_extension"

        // OpenGonic: the one extension whose saved login is relabelled after setLoginUser (relabelStoredUser), and whose
        // accounts show their subtitle and announce a switch (AccountLabel.showsDetail).
        const val OPENGONIC_ID = "opengonic"

        // [2026-11-14] The built-in Deezer extension's id, for AccountLabel.requiresAccount. The literal "deezer" elsewhere
        // (this class's Metadata, CastSessionController.DEEZER_EXTENSION_ID) is left as it is.
        const val DEEZER_ID = "deezer"
    }

}