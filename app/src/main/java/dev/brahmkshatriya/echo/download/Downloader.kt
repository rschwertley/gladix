package dev.brahmkshatriya.echo.download

import android.media.MediaScannerConnection
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dev.brahmkshatriya.echo.common.clients.DownloadClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.models.DownloadContext
import dev.brahmkshatriya.echo.common.models.Progress
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.download.db.DownloadDatabase
import dev.brahmkshatriya.echo.download.db.models.ContextEntity
import dev.brahmkshatriya.echo.download.db.models.DownloadEntity
import dev.brahmkshatriya.echo.download.db.models.DownloadSummary
import dev.brahmkshatriya.echo.download.db.models.TaskType
import dev.brahmkshatriya.echo.download.exceptions.DownloaderExtensionNotFoundException
import dev.brahmkshatriya.echo.download.tasks.TaskManager
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getAs
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtensionOrThrow
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.isClient
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.EXTENSION_ID
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.withExtensionId
import dev.brahmkshatriya.echo.utils.Serializer.toData
import dev.brahmkshatriya.echo.utils.Serializer.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class Downloader(
    val app: App,
    val extensionLoader: ExtensionLoader,
    database: DownloadDatabase,
) {
    val unified = extensionLoader.unified.value

    suspend fun downloadExtension() = extensionLoader.misc.value
        .find { it.isClient<DownloadClient>() && it.isEnabled }
        ?: throw DownloaderExtensionNotFoundException()

    // Safety net for UNCAUGHT exceptions on this scope — the pattern App.scope, ExtensionLoader.scope and
    // PlayerService.scope all carry. This scope is the highest-exposure of the set: long-lived, on IO, and
    // it runs THIRD-PARTY extension code (DownloadClient) whose failures we do not control. Without a
    // handler an uncaught throw reaches the default uncaught handler and CRASHES — SupervisorJob only
    // prevents siblings being cancelled, it does not absorb the exception.
    // Routes to app.throwFlow so it degrades to the same non-fatal path as every other reported error.
    // CancellationException is never delivered to a CoroutineExceptionHandler (normal cancellation) — the
    // guard is defensive. runCatching so a failure to record can never re-crash or loop.
    // The `: CoroutineExceptionHandler` annotation is LOAD-BEARING, not style. Without it the property's
    // type must be inferred from the initializer, whose lambda body references `scope`, whose type is
    // inferred from an expression containing this handler — a cycle the compiler reports as "Type checking
    // has run into a recursive problem". Declaring the type lets it resolve `scope` without analysing this
    // body first. App.exceptionHandler and ExtensionLoader.exceptionHandler carry it for the same reason.
    private val exceptionHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        runCatching { scope.launch { app.throwFlow.emit(throwable) } }
    }
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineName("Downloader") + exceptionHandler
    )

    val dao = database.downloadDao()
    val downloadFlow = dao.getDownloadsFlow()
    private val contextFlow = dao.getContextFlow()
    private val downloadInfoFlow = downloadFlow.combine(contextFlow) { downloads, contexts ->
        downloads.map { download ->
            val context = contexts.find { download.contextId == it.id }
            Info(download, context, listOf())
        }
    }

    val taskManager = TaskManager(this)

    fun add(
        downloads: List<DownloadContext>
    ) = scope.launch {
        val concurrentDownloads = downloadExtension()
            .getAs<DownloadClient, Int> { concurrentDownloads }
            .getOrNull()?.takeIf { it > 0 } ?: 2
        taskManager.setConcurrency(concurrentDownloads)
        val contexts = downloads.mapNotNull { it.context }.distinctBy { it.id }.associate {
            it.id to dao.insertContextEntity(ContextEntity(0, it.id, it.toJson()))
        }
        downloads.forEach {
            dao.insertDownloadEntity(
                DownloadEntity(
                    0,
                    it.track.extras[EXTENSION_ID] ?: it.extensionId,
                    it.track.id,
                    contexts[it.context?.id],
                    it.sortOrder,
                    it.track.toJson(),
                    TaskType.Loading,
                )
            )
        }
        ensureWorker()
    }

    private val workManager by lazy { WorkManager.getInstance(app.context) }
    private fun ensureWorker() {
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(Constraints(NetworkType.CONNECTED, requiresStorageNotLow = true))
            .addTag(TAG)
            .build()
        workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.KEEP, request)
    }

    private val trackCache = ConcurrentHashMap<Long, Track>()
    fun getCachedTrack(id: Long): Track? = trackCache[id]
    suspend fun getTrackData(id: Long): Track? = trackCache[id] ?: dao.getDownloadData(id)
        ?.toData<Track>()?.getOrNull()?.also { trackCache[id] = it }

    private val servers = ConcurrentHashMap<String, Streamable.Media.Server>()
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    suspend fun getServer(
        trackId: Long, download: DownloadEntity
    ): Streamable.Media.Server {
        val key = trackId.toString()
        return mutexes.computeIfAbsent(key) { Mutex() }.withLock {
            servers[key] ?: run {
                val extensionId = download.extensionId
                val extension = extensionLoader.music.getExtensionOrThrow(extensionId)
                val streamable = download.track.getOrThrow()
                    .streamables.find { it.id == download.streamableId }!!
                extension.getAs<TrackClient, Streamable.Media.Server> {
                    val media =
                        loadStreamableMedia(streamable, true) as Streamable.Media.Server
                    media.sources.ifEmpty {
                        throw Exception("${trackId}: No sources found")
                    }
                    media
                }.getOrThrow().also { servers[key] = it }
            }
        }
    }

    fun cancel(trackId: Long) {
        taskManager.remove(trackId)
        val key = trackId.toString()
        scope.launch {
            val entity = dao.getDownloadEntity(trackId) ?: return@launch
            dao.deleteDownloadEntity(entity)
            entity.exceptionFile?.let {
                val file = File(it)
                if (file.exists()) file.delete()
            }
            servers.remove(key)
            mutexes.remove(key)
        }
    }

    fun restart(trackId: Long) {
        taskManager.remove(trackId)
        scope.launch {
            val download = dao.getDownloadEntity(trackId) ?: return@launch
            dao.insertDownloadEntity(
                download.copy(exceptionFile = null, finalFile = null, fullyDownloaded = false)
            )
            download.exceptionFile?.let {
                val file = File(it)
                if (file.exists()) file.delete()
            }
            servers.remove(trackId.toString())
            mutexes.remove(trackId.toString())
            ensureWorker()
        }
    }

    fun cancelAll() {
        taskManager.removeAll()
        scope.launch {
            val downloads = downloadFlow.first().filter { it.finalFile == null }
            downloads.forEach { download ->
                dao.deleteDownloadEntityById(download.id)
                servers.remove(download.id.toString())
                mutexes.remove(download.id.toString())
            }
        }
    }

    // deleteFiles = false: StreamableLoader.streamIfDownloadMissing, which drops a record whose file is gone.
    // One missing file must not cost another, still intact, download of the same track its file.
    fun deleteDownload(id: String, deleteFiles: Boolean = true) {
        scope.launch {
            val all = downloadFlow.first()
            val downloads = all.filter { it.trackId == id }
            downloads.forEach { download ->
                dao.deleteDownloadEntityById(download.id)
            }
            if (deleteFiles) deleteFinalFiles(downloads, all)
        }
    }

    fun deleteContext(id: String) {
        scope.launch {
            val contexts = contextFlow.first().filter { it.itemId == id }
            contexts.forEach { context ->
                dao.deleteContextEntity(context)
                val downloads = downloadFlow.first().filter {
                    it.contextId == context.id
                }
                downloads.forEach { download ->
                    dao.deleteDownloadEntityById(download.id)
                }
                deleteFinalFiles(downloads, downloadFlow.first())
            }
        }
    }

    /**
     * [2026-12-09] REMOVE DOWNLOAD ALSO DELETES THE FILE. deleteDownload and deleteContext used to drop
     * only the record, leaving the song in Download/Echo, where TaggingTask's scan had put it in
     * MediaStore, so the Offline extension (MediaStoreUtils reads MediaStore, with no file check) kept
     * listing it after it had been removed.
     * ⚠️ ONLY THE RECORD'S EXACT finalFile, ONLY IF IT EXISTS AND IS A FILE, NEVER A FOLDER, and never a
     * path another remaining record still uses (`all` minus `removed`): a shared file would otherwise
     * break that other download.
     * ⚠️ THE RECORD GOES EVEN WHEN THE FILE CANNOT. Records are removed first, unconditionally. A file
     * this app may not delete (scoped storage: one written by an earlier install, or moved or replaced
     * by another app) makes File.delete() return false or throw; the file is then left where it is,
     * and the user can delete it from a file manager.
     * After a delete, the path is scanned again so MediaStore drops its entry. Inferred, not read: a scan
     * of a path that no longer exists removes its MediaStore row, and on Android 11+ a File.delete()
     * through the storage layer may already have. The scan is cheap either way.
     */
    private fun deleteFinalFiles(removed: List<DownloadSummary>, all: List<DownloadSummary>) {
        val removedIds = removed.map { it.id }.toSet()
        val stillUsed = all.filter { it.id !in removedIds }.mapNotNull { it.finalFile }.toSet()
        removed.mapNotNull { it.finalFile }.distinct().filter { it !in stillUsed }.forEach { path ->
            val file = File(path)
            val deleted = runCatching { file.isFile && file.delete() }.getOrDefault(false)
            if (deleted) MediaScannerConnection.scanFile(app.context, arrayOf(path), null, null)
        }
    }

    data class Info(
        val download: DownloadSummary,
        val context: ContextEntity?,
        val workers: List<Pair<TaskType, Progress>>
    )

    val flow = downloadInfoFlow.combine(taskManager.progressFlow) { downloads, info ->
        downloads.map { (dl, context) ->
            val workers = info.filter { it.first.trackId == dl.id }.map { (a, b) -> a.type to b }
            Info(dl, context, workers)
        }.sortedByDescending { it.workers.size }
    }.stateIn(scope, SharingStarted.Eagerly, listOf())

    init {
        scope.launch {
            downloadInfoFlow.map { info ->
                info.filter { it.download.fullyDownloaded }.groupBy {
                    it.context?.id
                }.flatMap { (id, infos) ->
                    if (id == null) infos.mapNotNull {
                        getTrackData(it.download.id)
                            ?.withExtensionId(it.download.extensionId, false)
                    }
                    else listOfNotNull(infos.first().runCatching {
                        unified.db.getPlaylist(context?.mediaItem!!.getOrThrow())
                    }.getOrNull())
                }
            }.collect(unified.downloadFeed)
        }
    }

    companion object {
        private const val TAG = "Downloader"
    }
}