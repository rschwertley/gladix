package dev.brahmkshatriya.echo.ui.feed

import dev.brahmkshatriya.echo.common.models.Tab
import java.util.Locale

/**
 * [2026-12-30] Which tab of a Library is the Playlists one, for the Create Playlist button (ButtonsAdapter, LibraryHeader). Extensions name their tabs
 * freely and nothing marks this one, so it is found by id or title. The titles are the words for it in the app's languages, because
 * an extension can send them translated and the app has the plural in English only. Pure, so PlaylistsTabTest drives it.
 */
internal object PlaylistsTab {
    private val NAMES = setOf(
        "playlist", "playlisten", "playliste", "playlister", "wiedergabelisten", "listes de lecture", "listas de reproducción",
        "listas de reprodução", "llistes de reproducció", "afspeellijsten", "playlisty", "listy odtwarzania", "seznamy skladeb",
        "zoznamy skladieb", "lejátszási listák", "liste de redare", "çalma listeleri", "oynatma listeleri", "spellistor",
        "spillelister", "afspilningslister", "soittolistat", "plejliste", "плејлисте", "плейлисты", "плейлисти",
        "списки воспроизведения", "списки відтворення", "плэйлісты", "λίστες αναπαραγωγής", "قوائم التشغيل", "پلی\u200cلیست", "لیست پخش",
        "פלייליסטים", "רשימות השמעה", "प्लेलिस्ट", "প্লেলিস্ট", "প্লেলিষ্ট", "பிளேலிஸ்ட்", "daftar putar", "senarai main",
        "danh sách phát", "เพลย์ลิสต์", "プレイリスト", "再生リスト", "플레이리스트", "재생목록", "播放列表", "播放清單", "播放清单", "歌单", "歌單",
    )

    private fun String.normal() = trim().lowercase(Locale.ROOT)

    /**
     * The Playlists tab of [tabs], or null when there is none or more than one could be it. A tab called just that comes before one
     * that only has the word in its id or title ("Your playlists"). [names]: the app's own words for it, in the user's language.
     */
    fun find(tabs: List<Tab>, names: List<String> = emptyList()): Tab? {
        val known = NAMES + "playlists" + names.map { it.normal() }.filter { it.isNotEmpty() }
        fun Tab.keys() = listOf(id.normal(), title.normal())
        val exact = tabs.filter { tab -> tab.keys().any { it in known } }
        if (exact.isNotEmpty()) return exact.singleOrNull()
        return tabs.filter { tab -> tab.keys().any { key -> known.any { it in key } } }.singleOrNull()
    }

    /** Whether [tab] is that one; null when it cannot be told. */
    fun isIt(tabs: List<Tab>, tab: Tab?, names: List<String> = emptyList()): Boolean? = find(tabs, names)?.let { it.id == tab?.id }
}
