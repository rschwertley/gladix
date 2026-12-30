package dev.brahmkshatriya.echo.playback.listener

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RadioMatch: the artist and title keys, the multi-artist parts, the search query, and the `ta:`-key compatibility. */
class RadioMatchTest {

    private fun same(ca: String, ct: String, a: String, t: String) = RadioMatch.sameSong(ca, ct, listOf(a), t)

    @Test fun leadingTheIsIgnoredBothWays() {
        assertTrue(same("The Ronettes", "Be My Baby", "Ronettes", "Be My Baby"))
        assertTrue(same("Ronettes", "Be My Baby", "The Ronettes", "Be My Baby"))
        assertTrue(same("The Beach Boys", "God Only Knows", "Beach Boys", "God Only Knows"))
    }

    /** [2026-12-30] The user's 1219 report: "Neil Diamond/Neil Diamond" played right after Neil Diamond. */
    @Test fun aNameWrittenTwiceIsOneArtist() {
        val repeated = listOf(
            "Neil Diamond/Neil Diamond", "Neil Diamond / neil diamond", "Neil Diamond; Neil Diamond", "Neil Diamond & Neil Diamond",
            "Neil Diamond feat. Neil Diamond", "Neil Diamond, Neil Diamond, Neil Diamond",
        )
        for (name in repeated) {
            assertEquals("Neil Diamond", RadioMatch.once(name))
            assertEquals(RadioMatch.dedupKey("Sweet Caroline", "Neil Diamond"), RadioMatch.dedupKey("Sweet Caroline", name))
            assertEquals("neil diamond", RadioShaping.artistKey(name))
            assertTrue(same(name, "Sweet Caroline", "Neil Diamond", "Sweet Caroline"))
        }
    }

    @Test fun otherNamesStayWhole() {
        for (name in listOf("AC/DC", "Simon & Garfunkel", "The The", "Duran Duran", "Neil Diamond/Barbra Streisand", "Hall & Oates", "/", "")) {
            assertEquals(name, RadioMatch.once(name))
            assertEquals(name.lowercase(), RadioShaping.artistKey(name))
        }
    }

    @Test fun caseIsIgnored() {
        assertTrue(same("THE TEMPTATIONS", "My Girl", "Temptations", "My Girl"))
        assertTrue(same("Frankie Valli", "Can't Take My Eyes off You", "Frankie Valli", "Can't Take My Eyes Off You"))
    }

    @Test fun ampersandAndAndAreTheSame() {
        assertTrue(same("The Mamas & The Papas", "California Dreamin'", "Mamas and the Papas", "California Dreamin'"))
    }

    @Test fun aTrailingAkaIsDropped() {
        assertTrue(same("Sonny & Cher (aka Ceasar & Cleo)", "I Got You Babe", "Sonny & Cher", "I Got You Babe"))
    }

    @Test fun featuringIsDropped() {
        assertTrue(same("Mark Ronson feat. Bruno Mars", "Uptown Funk", "Mark Ronson", "Uptown Funk"))
    }

    @Test fun onePartOfAMultiArtistNameMatches() {
        assertTrue(same("Frankie Valli", "Sherry", "Frankie Valli & The Four Seasons", "Sherry"))
        assertTrue(same("Frankie Valli & The Four Seasons", "Sherry", "Frankie Valli", "Sherry"))
    }

    @Test fun versionSuffixesAreDropped() {
        assertTrue(same("Van Morrison", "Sweet Thing (1999 Remaster)", "Van Morrison", "Sweet Thing"))
        assertTrue(same("The Beach Boys", "Good Vibrations - Remastered 2001", "Beach Boys", "Good Vibrations"))
        assertTrue(same("The Beach Boys", "God Only Knows [Mono]", "Beach Boys", "God Only Knows"))
        assertTrue(same("The Beach Boys", "Don't Worry Baby", "Beach Boys", "Don't Worry Baby - Live at the Cow Palace"))
        assertTrue(same("The Beach Boys", "Don't Worry Baby (Live 1964) [Mono]", "Beach Boys", "Dont Worry Baby"))
    }

    @Test fun differentSongsOrArtistsDoNotMatch() {
        assertFalse(same("The Beach Boys", "Wouldn't It Be Nice", "Beach Boys", "God Only Knows"))
        assertFalse(same("The Ronettes", "Be My Baby", "Crystals", "Be My Baby"))
        assertFalse(same("The Beach Boys", "Good Vibrations", "Beach Boys", "Good Vibrations Reprise"))
    }

    @Test fun theQueryDropsTheAndSuffixes() {
        assertEquals("ronettes be my baby", RadioMatch.query("The Ronettes", "Be My Baby"))
        assertEquals("mamas papas california dreamin", RadioMatch.query("The Mamas & The Papas", "California Dreamin' - Single Version"))
        assertEquals("van morrison sweet thing", RadioMatch.query("Van Morrison", "Sweet Thing (1999 Remaster)"))
        assertEquals("beach boys", RadioMatch.query("Beach Boys", null))
    }

    @Test fun aSingleWordTheArtistKeepsIt() {
        assertEquals("the", RadioMatch.artistKey("The The"))
        assertTrue(same("The The", "This Is the Day", "The The", "This Is the Day"))
    }

    // ── The dedup key (PlayerRadio's `ta:` key) ──

    @Test fun liveAndMonoVersionsAreOneSong() {
        val seed = RadioMatch.dedupKey("Don't Worry Baby", "The Beach Boys")
        for (t in listOf(
            "Don't Worry Baby (Live 1964)",
            "Don't Worry Baby - Live at the Cow Palace",
            "Don't Worry Baby [Mono]",
            "Don't Worry Baby - 1964",
            "Don't Worry Baby - Remastered 2001",
            "Don't Worry Baby (Live) [Stereo]",
        )) assertEquals(t, seed, RadioMatch.dedupKey(t, "Beach Boys"))
    }

    @Test fun aSeedAndThreeLiveVersionsKeepOne() {
        val titles = listOf(
            "Don't Worry Baby", "Don't Worry Baby (Live 1964)", "Don't Worry Baby - Live at the Cow Palace",
            "Don't Worry Baby [Mono]", "Little Deuce Coupe",
        )
        val kept = titles.distinctBy { RadioMatch.dedupKey(it, "Beach Boys") }
        assertEquals(listOf("Don't Worry Baby", "Little Deuce Coupe"), kept)
    }

    @Test fun movementsAndPartsStayApart() {
        val a = RadioMatch.dedupTitleKey("Piano Sonata No. 14, Op. 27 - I. Adagio sostenuto")
        val b = RadioMatch.dedupTitleKey("Piano Sonata No. 14, Op. 27 - II. Allegretto")
        assertFalse(a == b)
        assertFalse(RadioMatch.dedupTitleKey("Medley - Part 1") == RadioMatch.dedupTitleKey("Medley - Part 2"))
    }

    @Test fun differentArtistsStayApart() {
        assertFalse(RadioMatch.dedupKey("Be My Baby", "The Ronettes") == RadioMatch.dedupKey("Be My Baby", "Crystals"))
    }

    /** The old `ta:` key: stripVersionSuffix(title) and the artist, both lower case. Equal there must stay equal. */
    @Test fun dedupKeyNeverSplitsWhatTheOldKeyMerged() {
        fun old(t: String, a: String) = "${RadioMatch.stripVersionSuffix(t).lowercase()}\u0000${a.trim().lowercase()}"
        val pairs = listOf(
            ("Underwater" to "The Frogmen") to ("Underwater" to "The Frogmen"),
            ("Underwater (Remastered)" to "THE FROGMEN") to ("UNDERWATER (Live)" to "the frogmen"),
            ("Foo (Live - 1964)" to "Bar") to ("Foo (Mono)" to "bar"),
            ("Song - Part 2 (Live)" to "X & Y") to ("song - part 2" to "x & y"),
            ("!!! (Live)" to "A") to ("!!! (Mono)" to "a"),
        )
        for ((p, q) in pairs) {
            assertEquals(old(p.first, p.second), old(q.first, q.second))
            assertEquals(RadioMatch.dedupKey(p.first, p.second), RadioMatch.dedupKey(q.first, q.second))
        }
    }

    /** Coarser than PlayerRadio's `ta:` title (stripVersionSuffix, lower case): equal there means equal here. */
    @Test fun titleKeyNeverSplitsWhatTheTaKeyMerges() {
        val pairs = listOf(
            "Underwater" to "underwater",
            "Underwater (Remastered)" to "UNDERWATER (Live)",
            "Foo (Live - 1964)" to "Foo (Mono)",
            "Don't Worry Baby (Live)" to "don't worry baby",
        )
        for ((a, b) in pairs) {
            assertEquals(RadioMatch.stripVersionSuffix(a).lowercase(), RadioMatch.stripVersionSuffix(b).lowercase())
            assertEquals(RadioMatch.titleKey(a), RadioMatch.titleKey(b))
        }
    }
}
