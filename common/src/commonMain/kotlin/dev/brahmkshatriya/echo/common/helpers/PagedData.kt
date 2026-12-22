package dev.brahmkshatriya.echo.common.helpers

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A class that represents a paginated data. Used to load data in chunks.
 *
 * If the data is continuous, use [Continuous].
 * ```kotlin
 * val data = PagedData.Continuous { continuation ->
 *     val (tracks, nextContinuation) = api.loadTracks(continuation)
 *     Page(tracks, nextContinuation)
 * }
 * ```
 *
 * If the data is not continuous, you can just use [Single].
 * ```kotlin
 * val data = PagedData.Single { api.loadTracks() }
 * ```
 *
 * If you want to concatenate multiple paged data, use [Concat].
 * ```kotlin
 * val data = PagedData.Concat(
 *     PagedData.Single { api.loadTracks() },
 *     PagedData.Continuous { api.loadTracksPage(it) }
 *     // Add more sources here
 * )
 * ```
 * @param T The type of data
 */
sealed class PagedData<T : Any> {

    /**
     * To clear all the cache of paged data
     */
    abstract fun clear()

    /**
     * To load all the data
     *
     * @return A list of all the data
     */
    suspend fun loadAll(): List<T> {
        return mutex.withLock { loadAllInternal() }
    }

    abstract suspend fun loadAllInternal(): List<T>
    abstract suspend fun loadListInternal(continuation: String?): Page<T>

    private val mutex = Mutex()
    suspend fun loadPage(continuation: String?): Page<T> {
        return mutex.withLock { loadListInternal(continuation) }
    }

    abstract fun invalidate(continuation: String?)

    abstract fun <R : Any> map(block: suspend (Result<List<T>>) -> List<R>): PagedData<R>

    /**
     * A class representing a single page of data.
     *
     * @param load The function to load the list of data
     */
    class Single<T : Any>(
        val load: suspend () -> List<T>
    ) : PagedData<T>() {
        private var loaded = false
        val items = mutableListOf<T>()
        private suspend fun loadList(): List<T> {
            if (loaded) return items
            items.addAll(load())
            loaded = true
            return items
        }

        override fun clear() {
            items.clear()
            loaded = false
        }

        /**
         * To load all the data
         *
         * @return A list of all the data
         */
        override suspend fun loadAllInternal() = loadList()
        override suspend fun loadListInternal(continuation: String?): Page<T> {
            return Page(loadList(), null)
        }

        override fun invalidate(continuation: String?) {
            clear()
        }

        override fun <R : Any> map(block: suspend (Result<List<T>>) -> List<R>): PagedData<R> {
            return Single { block(runCatching { load() }) }
        }
    }

    /**
     * A class representing a continuous page of data.
     *
     * This class is used to load data in chunks.
     * It takes a function that loads a page of data, with the given continuation token
     * and returns a [Page] with the next continuation token.
     *
     * If next continuation token is `null`, it means there is no more data to load.
     * The initial call to load will have a `null` continuation token.
     *
     * Example for using with an API that uses Strings as continuation tokens:
     * ```kotlin
     * val data = PagedData.Continuous { continuation ->
     *   val (tracks, nextCont) = api.loadTracks(continuation)
     *   Page(tracks, nextCont)
     * }
     * ```
     *
     * Example for using with an API that uses Integers as continuation tokens:
     * ```kotlin
     * val totalTracks = api.getTotalTracks()
     * val data = PagedData.Continuous { continuation ->
     *    val contInt = continuation?.toIntOrNull() ?: 0
     *    val tracks = api.loadTracks(contInt)
     *    val nextContinuation = contInt + 10
     *    if (nextContinuation >= totalTracks) Page(tracks, null)
     *    else Page(tracks, nextContinuation)
     * }
     * ```
     * @param load The function to load a [Page] for a given continuation token
     */
    class Continuous<T : Any>(
        val load: suspend (continuation: String?) -> Page<T>,
    ) : PagedData<T>() {

        private val itemMap = mutableMapOf<String?, Page<T>>()
        override suspend fun loadListInternal(continuation: String?): Page<T> {
            val page = itemMap.getOrPut(continuation) {
                val (data, cont) = load(continuation)
                Page(data, cont)
            }
            return page
        }

        override fun invalidate(continuation: String?) {
            itemMap.remove(continuation)
        }

        override fun clear() = itemMap.clear()

        // [2026-12-22] Three stops, each keeping what was loaded; until now only a null continuation ended this loop. A
        // continuation used before gets its cached page from itemMap with no request, so the same items were added until
        // memory ran out (Crashlytics 83da38e0, 1193; the repeat is inferred, the report has no continuations). The app calls
        // BoundedLoadAll instead of this; extensions call this one themselves.
        // - Any repeated continuation, so a cycle of any length.
        // - 50,000 items, the same as BoundedLoadAll.ITEM_CEILING.
        // - 10 empty pages in a row (chosen, not measured). Not the first one: an empty first page with more after it is real.
        // The limits are locals so the public ABI stays as it is.
        override suspend fun loadAllInternal(): List<T> {
            val maxItems = 50_000
            val maxEmptyPages = 10
            val list = mutableListOf<T>()
            val used = hashSetOf<String>()
            var emptyPages = 0
            var key: String? = null
            while (true) {
                val page = loadListInternal(key)
                list.addAll(page.data.take(maxItems - list.size))
                emptyPages = if (page.data.isEmpty()) emptyPages + 1 else 0
                val next = page.continuation ?: break
                if (list.size >= maxItems || emptyPages >= maxEmptyPages || !used.add(next)) break
                key = next
            }
            return list
        }

        override fun <R : Any> map(block: suspend (Result<List<T>>) -> List<R>): PagedData<R> {
            return Continuous { continuation ->
                val result = runCatching { load(continuation) }
                Page(block(result.map { it.data }), result.getOrNull()?.continuation)
            }
        }
    }

    /**
     * A class representing a concatenation of multiple data sources.
     *
     * This class is used to concatenate multiple data sources into a single source.
     * It takes multiple [PagedData] sources and loads them one after the other.
     *
     * Example:
     * ```kotlin
     * val data = PagedData.Concat(
     *     PagedData.Single { api.loadShelves() },
     *     PagedData.Continuous { api.loadShelvesPage(it) },
     *     // Add more sources here
     * )
     * ```
     * @param sources The list of [PagedData] sources to concatenate
     */
    class Concat<T : Any>(
        private vararg val sources: PagedData<T>
    ) : PagedData<T>() {
        init {
            require(sources.isNotEmpty()) { "Concat must have at least one source" }
        }

        override fun clear() = sources.forEach { it.clear() }
        override suspend fun loadAllInternal(): List<T> = sources.flatMap { it.loadAll() }

        override fun <R : Any> map(block:suspend (Result<List<T>>) -> List<R>): PagedData<R> {
            return Concat(*sources.map { it.map(block) }.toTypedArray())
        }

        private fun splitContinuation(continuation: String?): Pair<Int, String?> {
            if (continuation == null) return 0 to null
            val index = continuation.substringBefore("_").toIntOrNull() ?: -1
            val token = continuation.substringAfter("_")
            return index to token
        }

        private fun combine(index: Int, token: String?): String {
            return "${index}_${token ?: ""}"
        }

        override suspend fun loadListInternal(continuation: String?): Page<T> {
            val (index, token) = splitContinuation(continuation)
            val source = sources.getOrNull(index) ?: return Page(emptyList(), null)
            val page = source.loadPage(token)
            return if (page.continuation != null) Page(page.data, combine(index, page.continuation))
            else Page(page.data, combine(index + 1, null))
        }

        override fun invalidate(continuation: String?) {
            val (index, token) = splitContinuation(continuation)
            val source = sources.getOrNull(index)
            source?.invalidate(token)
        }
    }

    class Suspend<T : Any>(
        private val getter: suspend () -> PagedData<T>
    ) : PagedData<T>() {
        private val mutex = Mutex()
        private var _data: PagedData<T>? = null
        private suspend fun data(): PagedData<T> {
            return _data ?: mutex.withLock { getter() }.also { _data = it }
        }

        override fun clear() {
            _data?.clear()
        }

        override suspend fun loadAllInternal(): List<T> {
            return data().loadAll()
        }

        override fun <R : Any> map(block: suspend (Result<List<T>>) -> List<R>): PagedData<R> {
            return Suspend { data().map(block) }
        }

        override suspend fun loadListInternal(continuation: String?): Page<T> {
            return data().loadPage(continuation)
        }

        override fun invalidate(continuation: String?) {
            _data?.invalidate(continuation)
        }
    }

    companion object {
        fun <T : Any> empty() = Single<T> { emptyList() }
    }
}