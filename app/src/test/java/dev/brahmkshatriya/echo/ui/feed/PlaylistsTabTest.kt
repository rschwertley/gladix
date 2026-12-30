package dev.brahmkshatriya.echo.ui.feed

import dev.brahmkshatriya.echo.common.models.Tab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [2026-12-30] PlaylistsTab: the tab with the Create Playlist button, for tab lists as extensions send them. */
class PlaylistsTabTest {

    private fun find(vararg tabs: Pair<String, String>, names: List<String> = emptyList()) =
        PlaylistsTab.find(tabs.map { (id, title) -> Tab(id, title) }, names)?.id

    @Test fun foundByIdOrTitle() {
        assertEquals("playlists", find("all" to "All", "playlists" to "Playlists", "albums" to "Albums"))
        assertEquals("Playlists", find("Playlists" to "Playlists", "Folders" to "Folders"))
        assertEquals("FEmusic_liked_playlists", find("FEmusic_history" to "History", "FEmusic_liked_playlists" to "Playlists"))
        assertEquals("FEmusic_liked_playlists", find("FEmusic_history" to "?", "FEmusic_liked_playlists" to "?"))
        assertEquals("2", find("1" to "All", "2" to "Your Playlists"))
    }

    @Test fun foundByATranslatedTitle() {
        for (title in listOf("Плейлисты", "Listas de reproducción", "PLAYLISTEN", "プレイリスト", "播放列表", "Çalma listeleri", "재생목록"))
            assertEquals(title, "2", find("1" to "x", "2" to title))
        assertEquals("2", find("1" to "x", "2" to "Zoz", names = listOf("zoz", "")))
    }

    @Test fun theTabCalledJustThatWins() {
        assertEquals("b", find("a" to "Liked playlists", "b" to "Playlists"))
    }

    @Test fun nullWhenItCannotBeTold() {
        assertNull(find())
        assertNull(find("local" to "Local", "other" to "Other"))
        assertNull(find("a" to "My playlists", "b" to "Followed playlists"))
    }

    @Test fun isItSaysYesNoOrUnknown() {
        val tabs = listOf(Tab("all", "All"), Tab("playlists", "Playlists"))
        assertEquals(true, PlaylistsTab.isIt(tabs, tabs[1]))
        assertEquals(false, PlaylistsTab.isIt(tabs, tabs[0]))
        assertNull(PlaylistsTab.isIt(tabs.take(1), tabs[0]))
        assertNull(PlaylistsTab.isIt(emptyList(), null))
    }
}
