package dev.brahmkshatriya.echo.ui.main.search

import dev.brahmkshatriya.echo.common.models.QuickSearchItem
import dev.brahmkshatriya.echo.ui.main.search.SearchViewModel.Companion.decodeHistory
import dev.brahmkshatriya.echo.ui.main.search.SearchViewModel.Companion.encodeHistory
import dev.brahmkshatriya.echo.ui.main.search.SearchViewModel.Companion.forEmptyBox
import dev.brahmkshatriya.echo.ui.main.search.SearchViewModel.Companion.isSavedByUs
import dev.brahmkshatriya.echo.ui.main.search.SearchViewModel.Companion.savedByUs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [2026-12-30] What the empty search box shows, and when a search is saved. */
class SearchHistoryTest {

    private val saved = listOf(savedByUs("abba"), savedByUs("toto"))

    @Test fun ourListWhenTheExtensionHasNothing() {
        assertEquals(saved, forEmptyBox(emptyList(), saved, keepsOwn = false))
        assertEquals(saved, forEmptyBox(null, saved, keepsOwn = false))
    }

    @Test fun theExtensionsOwnListIsLeftAlone() {
        val own = listOf(QuickSearchItem.Query("queen", true), QuickSearchItem.Query("popular", false))
        assertEquals(own, forEmptyBox(own, saved, keepsOwn = true))
        assertEquals(own, forEmptyBox(own, saved, keepsOwn = false))
    }

    @Test fun neverOursWhenTheExtensionsHistoryIsClearedOrOff() {
        assertTrue(forEmptyBox(emptyList(), saved, keepsOwn = true).isEmpty())
        assertTrue(forEmptyBox(null, saved, keepsOwn = true).isEmpty())
    }

    @Test fun ourEntriesAreToldFromTheExtensions() {
        assertTrue(savedByUs("abba").isSavedByUs())
        assertFalse(QuickSearchItem.Query("abba", true).isSavedByUs())
    }

    @Test fun aCommaStaysPartOfTheSearch() {
        val searches = listOf("Crosby, Stills & Nash", "abba", "say \"hi\"")
        assertEquals(searches, decodeHistory(encodeHistory(searches), old = null))
    }

    @Test fun theOldListIsReadAsItWas() {
        assertEquals(listOf("abba", "toto"), decodeHistory(list = null, old = "abba,toto,,abba"))
        assertEquals(listOf("queen"), decodeHistory(encodeHistory(listOf("queen")), old = "abba"))
        assertTrue(decodeHistory(null, null).isEmpty())
        // Emptied by the user: the old list does not come back.
        assertTrue(decodeHistory(encodeHistory(emptyList()), old = "abba").isEmpty())
    }

    @Test fun aRefreshDoesNotSaveTheSearchAgain() {
        val once = SearchViewModel.OncePerSearch()
        assertTrue(once.isNew("ytm", "abba"))
        assertFalse(once.isNew("ytm", "abba"))
        assertTrue(once.isNew("deezer", "abba"))
        assertFalse(once.isNew("ytm", "abba"))
        assertTrue(once.isNew("ytm", "toto"))
        assertFalse(once.isNew("ytm", ""))
        assertTrue(once.isNew("ytm", "toto"))
    }
}
