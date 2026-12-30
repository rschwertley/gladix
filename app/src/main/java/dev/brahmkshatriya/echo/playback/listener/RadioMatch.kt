package dev.brahmkshatriya.echo.playback.listener

import java.text.Normalizer

/**
 * [2026-12-06] HOW A RADIO CANDIDATE IS COMPARED WITH A SEARCH RESULT, AND WHAT IS SEARCHED FOR. Pure, so RadioMatchTest can
 * drive it; RadioFallback's SearchMatcher is the caller.
 *
 * WHY. An OpenGonic station on "Don't Worry Baby" matched 0 of 30 candidates (RADIOFB 2026-12-06). Two causes, both read from
 * source. (1) OpenGonic's index search (its IndexSearch.scan) keeps a song only when EVERY query word starts a word of its
 * title or artist, so "The Ronettes Be My Baby" finds nothing in a library that files the artist as "Ronettes". (2) The old
 * compare took the first result only and required its first artist to equal the candidate's after lowercasing, so
 * "the beach boys" never equalled "beach boys".
 *
 * STILL EXACT, NOT FUZZY. Both sides are reduced to keys and the keys must be equal; nothing is scored. The reductions:
 *   title  - the version suffix ("(1999 Remaster)", "[Mono]", " - Remastered 2001", " - Live at the Cow Palace"), then
 *            case, accents, apostrophes and punctuation.
 *   artist - a trailing "( ... )", a featuring credit, a leading "The", "&" and "and", then the same cleanup.
 * An artist also matches one part of a multi-artist name ("Frankie Valli" in "Frankie Valli & The Four Seasons").
 *
 * ⚠️ THE TITLE KEY IS COARSER THAN PlayerRadio's `ta:` KEY, NEVER FINER: it starts from [stripVersionSuffix] and only takes
 * more away, so two titles equal under the `ta:` key are always equal here. It is not used for the append dedup.
 * [2026-12-06] The append dedup uses [dedupKey], the same idea with a narrower " - " cut (see [dedupTitleKey]).
 */
internal object RadioMatch {

    // ⚠⚠ THE SINGLE APP-SIDE DEFINITION of the version-suffix strip, moved here from PlayerRadio's companion on 2026-12-06 so
    // a JVM test can reach it; PlayerRadio.stripVersionSuffix delegates. The reasons it is not in `common`, and the mirror in
    // DeezerRadioClient, are in the note at PlayerRadio.stripVersionSuffix.
    private val VERSION_SUFFIX = Regex("""\s*\(.*\)\s*$""", RegexOption.IGNORE_CASE)

    fun stripVersionSuffix(s: String) = s.replace(VERSION_SUFFIX, "").trim()

    private val BRACKET_SUFFIX = Regex("""\s*\[.*]\s*$""")
    private val FEATURING = Regex("""\s+(feat\.?|ft\.?|featuring)\s.*$""", RegexOption.IGNORE_CASE)
    private val PARTS = Regex("""\s*(?:&|,|;|/|\band\b|\bwith\b)\s*""", RegexOption.IGNORE_CASE)
    private val NOT_WORD = Regex("""[^\p{L}\p{N}]+""")
    private val MARKS = Regex("""\p{M}+""")

    /** Lower case, no accents, no apostrophes, words split on everything else. */
    // [2026-12-27] Internal, not private: RadioVersions reads titles the same way.
    fun words(s: String): List<String> =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(MARKS, "")
            .replace("'", "").replace("’", "")
            .split(NOT_WORD).filter { it.isNotEmpty() }

    /** [s] with "( ... )" and "[ ... ]" suffixes taken off, as many as there are. */
    private fun stripSuffixes(s: String): String {
        var t = s.trim()
        while (true) {
            val next = stripVersionSuffix(t).replace(BRACKET_SUFFIX, "").trim()
            if (next == t) return t
            t = next
        }
    }

    /** The title without its version suffix, as typed (case and punctuation kept): for the search query. */
    fun cleanTitle(title: String): String {
        val t = stripSuffixes(stripSuffixes(title).substringBefore(" - "))
        return t.ifEmpty { title.trim() }
    }

    fun titleKey(title: String): String {
        val base = stripVersionSuffix(title).lowercase()
        val w = words(cleanTitle(base))
        // Falls back to the `ta:` form itself, not to the raw title, so the key stays a function of that form.
        return if (w.isEmpty()) base else w.joinToString(" ")
    }

    // [2026-12-06] A " - ..." ending counts as a version only when it holds one of these (the user's decision for the dedup):
    // "- Live at the Cow Palace" and "- Remastered 2001" do, "- I. Adagio" and "- Part 2" do not.
    private val VERSION_WORD = Regex(
        """\b(live|remaster\w*|mono|stereo|version|mix|remix|edit|demo|take|outtake|sessions?|acoustic|single|album|""" +
            """instrumental|alternate|rehearsal|bonus|\d{4})\b|^\s*at\s""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * [2026-12-06] The title half of PlayerRadio's `ta:` dedup key (dedupKeys, recordStationSeed, the local fill's seed check).
     * Like [titleKey], except the " - " cut happens only when the part after it names a version ([VERSION_WORD]): the dedup
     * drops a song quietly on a false match, so two movements or two parts must stay apart, while matching can afford them.
     * Brackets and "( ... )" suffixes always go. Coarser than the old `ta:` title (stripVersionSuffix, lower case), never finer.
     */
    fun dedupTitleKey(title: String): String {
        val base = stripVersionSuffix(title).lowercase()
        var t = stripSuffixes(base)
        val dash = t.indexOf(" - ")
        if (dash >= 0 && VERSION_WORD.containsMatchIn(t.substring(dash + 3))) t = stripSuffixes(t.substring(0, dash))
        val w = words(t)
        return if (w.isEmpty()) base else w.joinToString(" ")
    }

    /** [2026-12-06] PlayerRadio's `ta:` key after the prefix: [dedupTitleKey], a NUL, [artistKey]. */
    fun dedupKey(title: String, artist: String): String = "${dedupTitleKey(title)}\u0000${artistKey(artist)}"

    // [2026-12-30] What can stand between two names in one artist field: PARTS, a featuring credit and a few signs.
    private val REPEATED = Regex(
        """\s*(?:[&,;/|+•·\\]|\band\b|\bwith\b|\bfeaturing\b|\bfeat\b\.?|\bft\b\.?)\s*""", RegexOption.IGNORE_CASE
    )

    /**
     * [2026-12-30] The name once when it is the same one written twice or more ("Neil Diamond/Neil Diamond"; 1219, a song radio had one
     * song twice because of it), and as it is otherwise: only when EVERY part is the same name, so AC/DC and duos stay. For comparing
     * and searching only, never shown.
     */
    fun once(name: String): String {
        val parts = name.split(REPEATED).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return name
        return if (parts.distinctBy { plainWords(it).joinToString(" ").ifEmpty { it.lowercase() } }.size == 1) parts.first() else name
    }

    /** The artist's words without a featuring credit, a trailing "( ... )", a leading "the", or "and". */
    private fun artistWords(name: String): List<String> = plainWords(once(name))

    private fun plainWords(name: String): List<String> {
        val w = words(stripSuffixes(name.replace(FEATURING, ""))).filter { it != "and" }
        return if (w.size > 1 && w.first() == "the") w.drop(1) else w
    }

    fun artistKey(name: String): String = artistWords(name).joinToString(" ")

    /** The full name's key and each part's ("Frankie Valli & The Four Seasons": also "frankie valli", "four seasons"). */
    fun artistKeys(name: String): Set<String> =
        (listOf(artistKey(name)) + name.replace(FEATURING, "").split(PARTS).map(::artistKey))
            .filter { it.isNotEmpty() }.toSet()

    /** True when [candidate] names one of [artists], or one of them names a part of [candidate]. */
    fun sameArtist(candidate: String, artists: List<String>): Boolean {
        val key = artistKey(candidate)
        if (key.isEmpty()) return false
        val parts = artistKeys(candidate)
        return artists.any { a -> key in artistKeys(a) || artistKey(a).let { it.isNotEmpty() && it in parts } }
    }

    fun sameSong(candidateArtist: String, candidateTitle: String, artists: List<String>, title: String): Boolean {
        val key = titleKey(candidateTitle)
        return key.isNotEmpty() && key == titleKey(title) && sameArtist(candidateArtist, artists)
    }

    /**
     * What to search for: the artist without "the", "&"/"and" or a featuring credit, then the clean title, as lower-case
     * words. Every word left must be in the song for OpenGonic's index to find it, so fewer words only widen the search; a
     * library that does say "The Ronettes" is still found, and "Mamas & Papas" is found from "The Mamas & The Papas".
     */
    fun query(artist: String, title: String?): String =
        (artistWords(artist).filter { it != "the" } + (title?.let { words(cleanTitle(it)) }.orEmpty())).joinToString(" ")
}
