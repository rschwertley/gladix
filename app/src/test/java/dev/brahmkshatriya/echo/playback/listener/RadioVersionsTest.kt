package dev.brahmkshatriya.echo.playback.listener

import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.playback.listener.RadioVersions.isStandIn
import dev.brahmkshatriya.echo.playback.listener.RadioVersions.withoutStandIns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [2026-12-27] RadioVersions: the titles and artists a radio skips, the ones it keeps, and a list of nothing else. */
class RadioVersionsTest {

    private fun skipped(title: String, vararg artists: String) = RadioVersions.isStandIn(title, artists.toList())

    @Test fun reRecordingsAreSkipped() {
        for (t in listOf(
            "Be My Baby (Rerecorded)",
            "Be My Baby (Re-Recorded)",
            "Be My Baby (RE RECORDED)",
            "Be My Baby [Re-Recording]",
            "Be My Baby (Rerecording)",
            "Be My Baby (Re-Recorded Version)",
            "Be My Baby (Re-Recorded / Remastered)",
            "Be My Baby - Re-Recorded",
            "Be My Baby \u2013 Rerecorded 2009",
            "Be My Baby - 2011 Re-Record",
            "Be My Baby (New Recording)",
            "Be My Baby (New 2012 Recording)",
            "Be My Baby (Newly Recorded)",
            "Be My Baby (Live) [Re-Recorded]",
            "Be My Baby (From \"Dirty Dancing\" (Re-Recorded))",
            "Be My Baby (Re-Recorded",
        )) assertTrue(t, skipped(t, "The Ronettes"))
    }

    @Test fun karaokeAndSoundAlikesAreSkipped() {
        for (t in listOf(
            "Yellow (Karaoke Version)",
            "Yellow [KARAOKE]",
            "Yellow - Karaoke",
            "Yellow (Backing Track)",
            "Yellow (Backing-Track Version)",
            "Yellow (In the Style of Coldplay)",
            "Yellow - in the style of Coldplay",
            "Yellow (Originally Performed By Coldplay)",
            "Yellow (Made Famous by Coldplay) [Instrumental]",
            "Love Story (Taylor's Version) [Karaoke Version]",
        )) assertTrue(t, skipped(t, "The Hit Crew"))
    }

    @Test fun karaokeActsAreSkippedByWholeWord() {
        assertTrue(skipped("Yellow", "Karaoke All Stars"))
        assertTrue(skipped("Yellow", "Coldplay", "Party Time KARAOKE"))
        assertFalse(skipped("Yellow", "Karaokers"))
    }

    @Test fun realVersionsStay() {
        for (t in listOf(
            "Yellow",
            "Yellow (2011 Remaster)",
            "Yellow - Remastered 2011",
            "Yellow (Live at Wembley)",
            "Yellow - Live",
            "Yellow (Acoustic)",
            "Yellow (Someone Remix)",
            "Yellow (Instrumental)",
            "Yellow (Pre-Recorded)",
            "Love Story (Taylor's Version)",
            "All Too Well (10 Minute Version) (Taylor's Version) (From The Vault)",
        )) assertFalse(t, skipped(t, "Coldplay"))
    }

    @Test fun theWordsInTheSongsOwnNameStay() {
        assertFalse(skipped("Karaoke", "Drake"))
        assertFalse(skipped("Karaoke (Live)", "Drake"))
        assertFalse(skipped("Karaoke - Remastered", "Drake"))
        assertFalse(skipped("New Recording", "Someone"))
        assertFalse(skipped("Backing Track Blues", "Someone"))
        // A video's title names the artist first.
        assertFalse(skipped("Drake - Karaoke", "Drake"))
        assertTrue(skipped("Drake - Karaoke (Karaoke Version)", "Drake"))
        assertTrue(skipped("Coldplay - Yellow - Karaoke", "Coldplay"))
    }

    @Test fun theAlbumIsNotRead() {
        val album = dev.brahmkshatriya.echo.common.models.Album(id = "a", title = "Karaoke Hits (Re-Recorded)")
        assertFalse(Track(id = "1", title = "Yellow", artists = listOf(Artist("c", "Coldplay")), album = album).isStandIn())
    }

    @Test fun aListOfNothingElseIsLeftWhole() {
        fun song(id: String, title: String) = Track(id = id, title = title)
        val real = song("1", "Yellow")
        val karaoke = song("2", "Yellow (Karaoke Version)")
        val other = song("3", "Clocks (Karaoke Version)")
        assertEquals(listOf(real), listOf(karaoke, real, other).withoutStandIns())
        assertEquals(listOf(karaoke, real), listOf(karaoke, real, other).withoutStandIns(keepId = "2"))
        assertEquals(listOf(karaoke, other), listOf(karaoke, other).withoutStandIns())
    }
}
