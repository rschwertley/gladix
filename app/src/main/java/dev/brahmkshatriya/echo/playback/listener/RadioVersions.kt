package dev.brahmkshatriya.echo.playback.listener

import dev.brahmkshatriya.echo.common.models.Track

/**
 * [2026-12-27] THE ONE RULE FOR SONGS RADIO SKIPS: re-recordings, and karaoke or sound-alike versions, called stand-ins here. Pure, so
 * RadioVersionsTest can drive it. Every song a radio adds passes PlayerRadio.appendDeduped, which asks it. The lists made from a
 * station directly ask it too, so they match Up Next: its page (StationSongs.asRadioPlays), Play on it (PlayerCallback.playItem) and
 * its Android Auto list. Never asked about the song a radio started from, or a song from an album, playlist or Library.
 *
 * IN STEP WITH THE USER'S TAGGING RULES, change both or neither: karaoke and sound-alikes never count as the song, a remaster is the
 * same recording, and length never decides.
 *
 * WHAT IS READ. The title, only inside brackets or after a dash, so a song called "Karaoke" plays. The version text an extension has is
 * already in the title (DeezerParser.toTrack puts VERSION there). Not Track.subtitle: it can hold the artist and album, and the album
 * name is never used (the user's decision). The artist name, for the whole word "karaoke" only.
 * KEPT because nothing here names them: remasters, live, acoustic, remixes, "(Taylor's Version)".
 */
internal object RadioVersions {

    // Matched on RadioMatch.words joined by one space, so capitals, accents, hyphens and spacing are already gone.
    private val MARKS = Regex(
        """\b(re ?record(ed|ings?)?|new (\d{4} )?recordings?|newly recorded|karaoke|backing ?tracks?|""" +
            """in the style of|originally performed by|made famous by)\b"""
    )
    private val KARAOKE = Regex("""\bkaraoke\b""")

    // A dash with a space on either side, or a long one: the hyphen in "Re-Recorded" or "Ne-Yo" is not one.
    private val DASH = Regex("""\s-+|-+\s|[\u2013\u2014]""")

    fun isStandIn(title: String, artists: List<String>): Boolean =
        artists.any { KARAOKE.containsMatchIn(plain(it)) } || asides(title, artists).any { MARKS.containsMatchIn(plain(it)) }

    fun Track.isStandIn(): Boolean = isStandIn(title, artists.map { it.name })

    /** The list without stand-ins, or as it was when it holds nothing else. [keepId]: a song the user picked, kept either way. */
    fun List<Track>.withoutStandIns(keepId: String? = null): List<Track> =
        filterNot { it.id != keepId && it.isStandIn() }.ifEmpty { this }

    private fun plain(s: String) = RadioMatch.words(s).joinToString(" ")

    /** What stands in brackets, and what follows a dash outside them. "Artist - Song" is a video's whole title: only Song is read. */
    private fun asides(title: String, artists: List<String>): List<String> {
        val inside = mutableListOf<String>()
        val outside = StringBuilder()
        var depth = 0
        var from = 0
        title.forEachIndexed { i, c ->
            when (c) {
                '(', '[', '{' -> if (depth++ == 0) from = i + 1
                ')', ']', '}' -> if (depth > 0 && --depth == 0) { inside += title.substring(from, i); outside.append(' ') }
                else -> if (depth == 0) outside.append(c)
            }
        }
        if (depth > 0) inside += title.substring(from)
        val parts = outside.split(DASH)
        val named = parts.size > 1 && RadioMatch.sameArtist(parts.first(), artists)
        return inside + parts.drop(if (named) 2 else 1)
    }
}
