package dev.brahmkshatriya.echo.ui.main.search

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.clients.QuickSearchClient
import dev.brahmkshatriya.echo.common.models.QuickSearchItem
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtension
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getIf
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getOrThrow
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class SearchViewModel(
    private val app: App,
    extensionLoader: ExtensionLoader
) : ViewModel() {
    val queryFlow = MutableStateFlow("")
    private val music = extensionLoader.music
    private val current = extensionLoader.current

    /**
     * Resolves the extension quick search should ask, the SAME WAY THE SEARCH FEED DOES
     * (`SearchFragment.feedData`'s loader: `music.getExtension(argId) ?: current`).
     *
     * ⚠⚠ THIS EXISTS BECAUSE OF AN EMPTY-STRING SENTINEL THAT NOBODY CHECKED, AND THE SENTINEL
     * IS THE ACTUAL DEFECT - not the fetch, not the observer. `SearchFragment` used to hold
     * `private var extensionId = ""` and pass it here. That field was assigned at exactly ONE place:
     * inside `feedData`'s LOADED lambda, AFTER a network search feed came back - not on creation, not
     * when the extension resolved, and not in the `cached` branch beside it. So until a search feed had
     * loaded, every quick search ran with `""`, and `""` IS INDISTINGUISHABLE FROM A REAL ID all the
     * way down:
     *   `getExtension("")` -> `find { it.id == "" }` -> null   (no error - a legitimate "not found")
     *   -> `defaultQuickSearch(null, ..)` -> `prefs(context) ?: return emptyList()`
     *   -> `quickFeed` latched EMPTY, WHICH RENDERS AS "NO SEARCH HISTORY".
     * Three layers, no throw, no log, no retry. Symptom: after a cold start the history list is empty
     * for the first few overlay opens and then starts working - the count being HOW MANY OPENS IT TAKES
     * FOR THE FEED LAMBDA TO RUN, i.e. EVENT-DRIVEN, NOT TIMED. That is why it looked like a race and
     * why "wait longer" never explained it.
     *
     * ⚠️ THE FIX BELONGS HERE, NOT AT THE OBSERVER AND NOT AT THE TRIGGER, and both of those
     * were reached for first. `SearchFragment`'s `observe(quickFeed)` was ALREADY CORRECT - a live
     * fragment-STARTED observer that renders any late write; the late write simply arrived EMPTY. And
     * fetching on overlay-open instead of on text-change would have called `quickSearch("")` and got
     * the same empty list. Both treat a symptom whose cause was one field away.
     *
     * ⚠️ INFERENCE, NOT MEASURED: `current` is set by `ExtensionLoader`'s init collector
     * (`music.collectLatest { setCurrentExtension() }`), a DIFFERENT coroutine on a different
     * dispatcher from this one, so `current.value` can still be null in the instant after
     * `getExtension` resumes. Hence `first { it != null }` rather than `.value` - it cannot observe
     * that gap. It parks forever if the music list is non-empty but EVERY extension is disabled
     * (`setCurrentExtension` returns early in exactly that case), which is harmless: nothing awaits
     * this, the coroutine dies with the ViewModel, and a screen with no enabled extension has no
     * history to show anyway.
     *
     * ⚠⚠ THIS DELIBERATELY DOES NOT APPLY ANDROID AUTO'S `aaEligible` GATING, AND COPYING IT
     * HERE WOULD BE A BUG RATHER THAN A HARDENING. `AndroidAutoCallback.getCurrentExtension` (and
     * `PlayerCallback`'s override) vet their candidate with `isEnabled && id != UNIFIED_ID`. The
     * question was raised here because `current` genuinely CAN hold Unified -
     * `ExtensionLoader.setCurrentExtension` is `list.find { it.id == last && it.isEnabled } ?:
     * list.firstOrNull { it.isEnabled }`, neither clause excluding UNIFIED_ID, and
     * `UnifiedExtension.metadata` carries `isEnabled = true`. It is reachable. It is also CORRECT.
     *
     * ⚠️ BECAUSE THE WRITE SIDE IS UNGATED AND KEYED BY EXTENSION. `SearchFragment.feedData`'s
     * loader does `music.getExtension(argId) ?: current.value!!` and then
     * `saveSearch(curr, query)` -> `curr.saveInHistory(context, query)`, which writes `search_history_list` into `curr.prefs(context)` -
     * and `ExtensionUtils.prefs` keys those SharedPreferences `extensionPrefId(type.name, id)`, i.e.
     * PER EXTENSION. Gating the READ while the WRITE stays ungated would point the two at DIFFERENT
     * PREFERENCE FILES: history saved under Unified, looked for under something else. The mismatch is
     * the thing the gate would create, not prevent. Same for the disabled axis - if `current` were
     * ever disabled, the SEARCH FEED ITSELF is loading from it, so history from anywhere else would be
     * history for searches the user never ran here.
     * `UnifiedExtension` implements `SearchFeedClient` but NOT `QuickSearchClient`, so its quick search
     * falls to `defaultQuickSearch` reading its own prefs - populated by that same `saveInHistory`.
     * Self-consistent by construction.
     *
     * ⚠️ AND THE AA PREDICATE IS NOT A GENERAL-PURPOSE ONE TO SHARE. It exists to VET
     * `lastBrowsedExtId` - an id parsed out of a browse tree a head unit may have cached, which the
     * notes at both `getCurrentExtension` bodies record as STILL untrustworthy on two surviving axes
     * (raciness, staleness). This path has no such field; it reads `current` directly, the same value
     * the rest of the UI is using. Do not factor the two together - see the reciprocal note there.
     */
    private suspend fun resolve(extensionId: String?) =
        music.getExtension(extensionId) ?: current.first { it != null }

    /**
     * Quick search results, EACH PAIRED WITH THE ID OF THE EXTENSION THAT PRODUCED IT.
     *
     * ⚠️ THE ID TRAVELS WITH THE ITEMS DELIBERATELY, AND THE PAIR IS WHAT MAKES THE SENTINEL
     * UNREPRESENTABLE. A separate id field - which is what `SearchFragment.extensionId` was - needs a
     * value before any result exists, so it needs a "not ready" default, and a String's only free one
     * is `""`. Pairing removes the question: an unresolved fetch contributes NO ELEMENTS, so there is
     * no id to invent, and a row's label cannot drift from the list it arrived with (e.g. if the user
     * switches extension between the fetch and the render).
     */
    val quickFeed = MutableStateFlow<List<Pair<String, QuickSearchItem>>>(emptyList())

    // The newest request, as extension id to text, and its job. Main thread only.
    private var latestRequest: Pair<String?, String>? = null
    private var quickSearchJob: Job? = null

    /**
     * Call on every change of the search field's text.
     *
     * [2026-12-21] ONLY THE NEWEST REQUEST MAY WRITE [quickFeed]. Each text change used to start its own request, with
     * no wait and nothing cancelled, so a slow answer for "be" could land after the one for "beach" and stay on screen.
     * Now typed text waits QUICK_SEARCH_WAIT_MS after the last keystroke, a new text cancels the request before it, and
     * the result is written on the main thread only if its request is still the newest.
     * - Empty text is the history (and trending) list. It doesn't wait, and the old suggestions are cleared at once.
     * - The same text again while its request runs is ignored: the page sets the field's text several times as it opens,
     *   and each one would cancel the history load, on a cold start in the middle of the extension's own setup.
     * - Submitting a search doesn't come through here (SearchFragment.submitQuery sets queryFlow), so it never waits.
     */
    fun quickSearch(extensionId: String?, query: String) {
        if (latestRequest == extensionId to query && quickSearchJob?.isActive == true) return
        startQuickSearch(extensionId, query)
    }

    private fun startQuickSearch(extensionId: String?, query: String) {
        val request = extensionId to query
        if (query.isBlank() && !latestRequest?.second.isNullOrBlank()) quickFeed.value = emptyList()
        latestRequest = request
        quickSearchJob?.cancel()
        quickSearchJob = viewModelScope.launch {
            if (query.isNotBlank()) delay(QUICK_SEARCH_WAIT_MS)
            val results = withContext(Dispatchers.IO) {
                val extension = resolve(extensionId)
                val result = extension?.getIf<QuickSearchClient, List<QuickSearchItem>> { quickSearch(query) }
                // A cancelled request stops here, whatever the extension made of the cancel: an empty list
                // (DeezerSearchClient.quickSearch catches everything) or an error, which would otherwise be shown.
                ensureActive()
                val answer = result?.getOrThrow(app.throwFlow)
                // [2026-12-30] Empty text and an extension that answers with nothing (YouTube Music always does): our saved searches.
                val list = if (query.isNotBlank() || extension == null) answer.orEmpty() else forEmptyBox(
                    answer, defaultQuickSearch(extension, app.context, query), keepsOwnHistory(extension, app.context, answer)
                )
                extension?.id?.let { id -> list.map { id to it } }.orEmpty()
            }
            if (latestRequest == request) quickFeed.value = results
        }
    }

    /**
     * Clears the whole search history for [extensionId] — the overlay's "Clear search history" action.
     *
     * ⚠️ ITERATES deleteQuickSearch RATHER THAN CALLING A BULK METHOD, BECAUSE THERE ISN'T ONE.
     * QuickSearchClient exposes only per-item deletion, so a bulk clear has to be expressed as "delete
     * each history entry". That is the honest shape for BOTH semantics currently in the tree:
     *   • an extension that deletes per entry (SearchViewModel.defaultDeleteSearch, used by Offline and
     *     Unified on the local store) removes each one and ends up empty — correct;
     *   • Deezer IGNORES the item and calls user.clearSearchHistory, so the FIRST call empties the account
     *     and the rest are redundant re-wipes of an already empty list — also correct, just wasteful.
     * A single call with an arbitrary item would be correct for Deezer and wrong for the first kind.
     *
     * Only `searched` items are passed: quickSearch("") returns history AND trending queries concatenated
     * (Deezer flags trending as searched=false), and trending is not the user's data to delete.
     * Refreshes once at the end rather than per deletion.
     * [2026-12-30] Our own saved list goes too, whatever is on screen: see [delete].
     */
    fun clearSearchHistory(extensionId: String?, query: String) {
        viewModelScope.launch {
            val extension = resolve(extensionId)
            val history = quickFeed.value.map { it.second }
                .filterIsInstance<QuickSearchItem.Query>()
                .filter { it.searched }
            history.forEach { item -> delete(extension, item) }
            extension?.prefs(app.context)?.edit { remove(SEARCH_HISTORY).remove(OLD_SEARCH_HISTORY) }
            refreshQuickSearch(extensionId, query)
        }
    }

    // Retained: no UI calls it since the per-row ✕ was removed on 2026-09-10 (see
    // search_mic_menu_white.xml), but it is the correct per-item operation and the thing to re-wire if a
    // per-entry deletion method ever becomes known for the extensions that need one.
    fun deleteSearch(extensionId: String?, item: QuickSearchItem, query: String) {
        viewModelScope.launch {
            val extension = resolve(extensionId)
            delete(extension, item)
            refreshQuickSearch(extensionId, query)
        }
    }

    // [2026-12-30] Always from our saved list, or an entry the extension deletes would come back from there. The extension is only
    // asked for entries of its own: it does not know ours.
    private suspend fun delete(extension: Extension<*>?, item: QuickSearchItem) {
        if (!item.isSavedByUs()) extension?.getIf<QuickSearchClient, Any?>(app.throwFlow) { deleteQuickSearch(item) }
        defaultDeleteSearch(extension, app.context, item)
    }

    private val savedSearches = OncePerSearch()

    /**
     * Saves [query] in our list for [extension]. [2026-12-30] Once per search: the page's loader calls this on every load, so a
     * refresh of the results put a search back that had just been cleared.
     */
    fun saveSearch(extension: Extension<*>, query: String) {
        if (savedSearches.isNew(extension.id, query)) extension.saveInHistory(app.context, query)
    }

    /** True the first time an extension loads the present search. Another text, empty included, starts over. */
    internal class OncePerSearch {
        private var query = ""
        private val extensions = HashSet<String>()

        @Synchronized
        fun isNew(extensionId: String, query: String): Boolean {
            if (query != this.query) {
                this.query = query
                extensions.clear()
            }
            return query.isNotBlank() && extensions.add(extensionId)
        }
    }

    // [2026-12-21] After a deletion: loads again even if the same request is running (it may have read the old history),
    // but not when the text changed during the deletion, since that text has its own, newer request.
    private fun refreshQuickSearch(extensionId: String?, query: String) {
        if (latestRequest == null || latestRequest?.second == query) startQuickSearch(extensionId, query)
    }

    companion object {
        private const val QUICK_SEARCH_WAIT_MS = 300L
        // [2026-12-30] A JSON list. It was "search_history", joined with commas, which split a search that has one ("Crosby, Stills
        // & Nash"). getHistory reads an old list once, as it is, and saves it here.
        private const val SEARCH_HISTORY = "search_history_list"
        private const val OLD_SEARCH_HISTORY = "search_history"
        private const val KEEPS_OWN_HISTORY = "keeps_own_search_history"
        private const val SAVED_BY_US = "gladix_saved_search"

        /**
         * [2026-12-30] What an empty search box shows: the extension's [answer], and our [saved] searches when it has nothing or did not
         * answer. Never ours for an extension that [keepsOwn] history: there, nothing means that it was cleared or turned off.
         */
        internal fun forEmptyBox(
            answer: List<QuickSearchItem>?, saved: List<QuickSearchItem>, keepsOwn: Boolean,
        ): List<QuickSearchItem> = when {
            !answer.isNullOrEmpty() -> answer
            keepsOwn -> emptyList()
            else -> saved
        }

        /**
         * [2026-12-30] Whether [extension] keeps the user's searches itself: it once answered an empty box with some, remembered in its
         * preferences, because a cleared history looks the same as none. Deezer by name, as its answer has popular searches only when
         * the history is off or cleared. An extension with its history off since before this is not recognised.
         */
        private fun keepsOwnHistory(extension: Extension<*>, context: Context, answer: List<QuickSearchItem>?): Boolean {
            if (extension.id == ExtensionLoader.DEEZER_ID) return true
            val setting = extension.prefs(context)
            if (setting.getBoolean(KEEPS_OWN_HISTORY, false)) return true
            if (answer.orEmpty().none { it.searched }) return false
            setting.edit { putBoolean(KEEPS_OWN_HISTORY, true) }
            return true
        }

        internal fun QuickSearchItem.isSavedByUs() = this is QuickSearchItem.Query && SAVED_BY_US in extras

        internal fun savedByUs(query: String) = QuickSearchItem.Query(query, true, mapOf(SAVED_BY_US to "true"))

        fun defaultQuickSearch(
            extension: Extension<*>?, context: Context, query: String
        ): List<QuickSearchItem> {
            val setting = extension?.prefs(context) ?: return emptyList()
            if (query.isNotBlank()) return emptyList()
            return getHistory(setting).map { savedByUs(it) }
        }

        fun defaultDeleteSearch(extension: Extension<*>?, context: Context, item: QuickSearchItem) {
            val setting = extension?.prefs(context) ?: return
            val history = getHistory(setting).toMutableList()
            if (!history.remove(item.title)) return
            setting.edit { putString(SEARCH_HISTORY, encodeHistory(history)) }
        }

        private fun getHistory(setting: SharedPreferences): List<String> {
            val old = setting.getString(OLD_SEARCH_HISTORY, null)
            val history = decodeHistory(setting.getString(SEARCH_HISTORY, null), old)
            if (old != null) setting.edit { putString(SEARCH_HISTORY, encodeHistory(history)).remove(OLD_SEARCH_HISTORY) }
            return history
        }

        internal fun encodeHistory(history: List<String>): String = Json.encodeToString(history)

        /** The saved searches from [list], or from the [old] comma-joined text when there is no list yet. */
        internal fun decodeHistory(list: String?, old: String?): List<String> {
            val saved = if (list == null) old.orEmpty().split(",")
            else runCatching { Json.decodeFromString<List<String>>(list) }.getOrDefault(emptyList())
            return saved.filter { it.isNotBlank() }.distinct().take(5)
        }

        fun Extension<*>.saveInHistory(context: Context, query: String) {
            if (query.isBlank()) return
            val setting = prefs(context)
            val history = getHistory(setting).toMutableList()
            history.add(0, query)
            setting.edit { putString(SEARCH_HISTORY, encodeHistory(history)) }
        }
    }
}