package dev.brahmkshatriya.echo.utils

import android.content.Context
import android.util.Log
import dev.brahmkshatriya.echo.utils.Serializer.json
import dev.brahmkshatriya.echo.utils.Serializer.toJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import java.io.File

object CacheUtils {

    // durable = true stores under filesDir instead of cacheDir, so Android's storage-pressure cache
    // wipe can't evict the entries. Used only for the Android Auto "auto/" Triple cache, whose loss
    // silently drops queue items; all other caches stay in cacheDir (disposable). The 50 MB LRU cap is
    // enforced identically in either location on every save — which matters more for filesDir, since the
    // OS won't reclaim it for us.
    fun cacheDir(context: Context, folderName: String, durable: Boolean = false) =
        File(if (durable) context.filesDir else context.cacheDir, "context/$folderName")
            .apply { mkdirs() }

    const val CACHE_FOLDER_SIZE = 50 * 1024 * 1024 //50MB

    // [2026-12-06] A trim goes down to this, not just under the cap, so it runs once per ~5 MB of writes, not on every save.
    private const val TRIM_TO = CACHE_FOLDER_SIZE * 9L / 10

    // [2026-12-06] Each folder's total bytes, by path, remembered for the process: one walk the first time a folder is saved to,
    // then kept up to date by writeCapped. Guarded by its own lock, which also serialises every save's write.
    private val folderBytes = HashMap<String, Long>()

    /**
     * [2026-12-06] THE SAVE, WITH THE 50 MB CAP KEPT AND ITS COST TAKEN OUT. The cap, the oldest-first order and the check on every
     * save are unchanged; only the cost is. The old loop walked the whole folder (one size read per file) on EVERY save, and over
     * the cap it also listed and sorted the folder per deleted file, sortBy reading each file's date again on every comparison.
     * Android Auto saves one entry per song row (AndroidAutoCallback's Track.toItem, the "auto" folder, full since Jul 8 at the
     * cap): AA-NODE 2026-12-06 measured ~70 ms a row, and 105 s for one OpenGonic folder. Now: the remembered total; over the cap,
     * one listing with each date read once, oldest deleted down to TRIM_TO, then one walk to resync.
     * A file deleted behind this map's back (ResumptionUtils clears cacheDir/context/queue directly) only leaves the total too
     * high, which means an earlier trim, never an over-cap folder; the trim's walk corrects it.
     */
    @PublishedApi
    internal fun writeCapped(dir: File, file: File, text: String) = synchronized(folderBytes) {
        var total = folderBytes[dir.path] ?: folderSize(dir)
        if (total > CACHE_FOLDER_SIZE) total = trim(dir)
        val old = if (file.exists()) file.length() else 0L
        // Remembered before the write, so a failed write still leaves a total the next save can use (the trim's walk, or 0 growth).
        folderBytes[dir.path] = total
        file.writeText(text)
        folderBytes[dir.path] = total + file.length() - old
    }

    private fun folderSize(dir: File): Long = dir.walk().filter { it.isFile }.sumOf { it.length() }

    private fun trim(dir: File): Long {
        val files = dir.listFiles()?.filter { it.isFile }?.map { it to it.lastModified() }?.sortedBy { it.second }
            ?: return folderSize(dir)
        var total = files.sumOf { it.first.length() }
        for ((f, _) in files) {
            if (total <= TRIM_TO) break
            val length = f.length()
            if (f.delete()) total -= length
        }
        return folderSize(dir)
    }

    inline fun <reified T> Context.saveToCache(
        id: String, data: T?, folderName: String = T::class.java.simpleName, durable: Boolean = false
    ) = runCatching {
        val fileName = id.hashCode().toString()
        val cacheDir = cacheDir(this, folderName, durable)
        writeCapped(cacheDir, File(cacheDir, fileName), data.toJson())
    }.onFailure {
        // Write failures (disk full, IO error) were silently swallowed — every caller discards the Result.
        // Surface folder + key (never the contents) so a lost save is visible in logcat.
        Log.e("CacheUtils", "saveToCache failed: folder=$folderName key=$id", it)
    }

    @OptIn(ExperimentalSerializationApi::class)
    inline fun <reified T> Context.getFromCache(
        id: String, folderName: String = T::class.java.simpleName, durable: Boolean = false,
        maxBytes: Long = Long.MAX_VALUE,
    ): T? {
        val fileName = id.hashCode().toString()
        val cacheDir = cacheDir(this, folderName, durable)
        val file = File(cacheDir, fileName)
        if (!file.exists()) return null
        // Size-gate BEFORE readText, parity with ResumptionUtils.getFromQueue: an oversized file — the
        // legacy cacheDir queue read backs the same fat-Track class as the build-1008 OOM — is skipped
        // UNREAD instead of pulled into memory. NOT deleted, matching this util's no-delete policy (a valid
        // file can fail a transient decode; the ancient cacheDir queue is a vanishing population, so a cheap
        // re-stat is fine). Default Long.MAX_VALUE = no gate, so every existing caller is byte-identical.
        if (file.length() > maxBytes) return null
        // Stream-decode instead of readText()+decodeFromString: readText built the whole file into one
        // String (the build-1013 queue-restore OOM vector, via the legacy cacheDir read). decodeFromStream
        // parses straight from a buffered stream — only the decoded objects are allocated, never a whole-file
        // String. Same Json instance → identical parse/result; the size-gate above is unchanged.
        return runCatching {
            file.inputStream().buffered().use { json.decodeFromStream<T>(it) }
        }.getOrElse {
            // Present but unreadable → SURFACE it, don't swallow (a swallowed decode failure is how the
            // queue bug hid for five fixes). NOT deleted: "corrupt" can be a transient software decode
            // failure (R8 / polymorphic drift) on a VALID file, and getFromCache backs the legacy queue
            // read (ResumptionUtils "queue") — deleting would turn that into permanent queue loss. Log
            // folder + key only, never the contents.
            Log.e("CacheUtils", "getFromCache unreadable: folder=$folderName key=$id", it)
            null
        }
    }
}
