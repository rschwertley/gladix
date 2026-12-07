package dev.brahmkshatriya.echo.playback.listener

import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.Answer
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.Candidate
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.Kind
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.MatchRun
import dev.brahmkshatriya.echo.playback.listener.RadioSourceChain.Seed
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [2026-12-06] RadioSourceChain against fake sources, a fake clock and a fake catalogue: the order, the stop at enough songs,
 * skipped and failed sources, a 429 moving on, the shared deadline, and the per-seed answer cache. RadioFallback's real
 * sources and PlayerRadio's empty-seed memory are not covered here (Android, network).
 */
class RadioSourceChainTest {

    private var clock = 0L

    private val seed = Seed(
        artist = "The Frogmen", title = "Underwater", isrc = null, album = null,
        recordingKey = "underwater\u0000the frogmen", kind = Kind.TRACK,
    )

    private fun song(n: Int) = Candidate("Artist $n", "Song $n")

    private fun track(c: Candidate) = Track(id = "${c.artist}/${c.title}", title = c.title!!, artists = listOf(Artist(c.artist, c.artist)))

    /** A source that answers [answer] after [costMs] of the fake clock, counting its calls. */
    private inner class FakeSource(
        override val name: String,
        private val answer: Answer,
        private val costMs: Long = 100,
        override val enabled: Boolean = true,
    ) : RadioSourceChain.Source {
        var calls = 0
        override suspend fun fetch(seed: Seed, budgetMs: Long): Answer {
            calls++
            clock += costMs
            return answer
        }
    }

    /** Matches a candidate when the catalogue holds it; one search each, [costMs] apiece. */
    private inner class FakeMatcher(
        private val catalogue: Set<Candidate>, private val costMs: Long = 10, private val failing: Boolean = false,
    ) : RadioSourceChain.Matcher {
        override suspend fun match(candidates: List<Candidate>, want: Int, budgetMs: Long): MatchRun {
            val matched = mutableListOf<Track>()
            var searched = 0
            for (c in candidates) {
                if (matched.size >= want) break
                searched++
                clock += costMs
                if (c in catalogue) matched += track(c)
            }
            return MatchRun(matched, searched, failed = failing && matched.isEmpty())
        }
    }

    private fun chain(vararg sources: RadioSourceChain.Source, cache: RadioSourceChain.AnswerCache = RadioSourceChain.AnswerCache({ clock })) =
        RadioSourceChain(sources.toList(), cache, now = { clock }, random = Random(1), minStepMs = 1_000)

    private val all = (1..20).map(::song)
    private val catalogue = all.toSet()

    @Test
    fun firstSourceWithEnoughSongsStopsTheChain() = runBlocking {
        val tidal = FakeSource("tidal", Answer.Songs(all.take(10)))
        val deezer = FakeSource("deezer", Answer.Songs(all.drop(10)))
        val out = chain(tidal, deezer).run(seed, FakeMatcher(catalogue), want = 6, totalBudgetMs = 14_000)
        assertEquals(6, out.tracks.size)
        assertEquals("tidal", out.source)
        assertEquals("ok", out.reason)
        assertEquals("ok", out.tidal)
        assertEquals(0, deezer.calls)
        assertFalse(out.allEmpty)
    }

    @Test
    fun shortSourcesAddUpInOrder() = runBlocking {
        val tidal = FakeSource("tidal", Answer.Songs(all.take(2)))
        val deezer = FakeSource("deezer", Answer.Songs(all.drop(2).take(2)))
        val lb = FakeSource("lb", Answer.Songs(all.drop(4).take(5)))
        val local = FakeSource("local", Answer.Songs(all.drop(9)))
        val out = chain(tidal, deezer, lb, local).run(seed, FakeMatcher(catalogue), 6, 14_000)
        assertEquals(6, out.tracks.size)
        assertEquals("tidal+deezer+lb", out.source)
        assertEquals(0, local.calls)
    }

    @Test
    fun deezerPublicIsLeftOutWhenDeezerPlays() = runBlocking {
        val tidal = FakeSource("tidal", Answer.Empty)
        val deezer = FakeSource("deezer", Answer.Songs(all))
        val lb = FakeSource("lb", Answer.Empty)
        val local = FakeSource("local", Answer.Empty)
        assertEquals(listOf(tidal, deezer, lb, local), RadioSourceChain.order(tidal, deezer, lb, local, deezerPlays = false))
        val sources = RadioSourceChain.order(tidal, deezer, lb, local, deezerPlays = true)
        assertEquals(listOf(tidal, lb, local), sources)
        val out = RadioSourceChain(sources, RadioSourceChain.AnswerCache({ clock }), now = { clock }, random = Random(1))
            .run(seed, FakeMatcher(catalogue), 6, 14_000)
        assertEquals(0, deezer.calls)
        assertTrue(out.allEmpty)
    }

    @Test
    fun disabledSourceIsSkippedNotFailed() = runBlocking {
        val tidal = FakeSource("tidal", Answer.Songs(all), enabled = false)
        val deezer = FakeSource("deezer", Answer.Empty)
        val out = chain(tidal, deezer).run(seed, FakeMatcher(catalogue), 6, 14_000)
        assertEquals(0, tidal.calls)
        assertEquals("off", out.tidal)
        assertEquals("empty", out.reason)
        assertTrue(out.allEmpty)
    }

    @Test
    fun rateLimitMovesOnAtOnceAndIsNotEmpty() = runBlocking {
        val tidal = FakeSource("tidal", Answer.RateLimited)
        val deezer = FakeSource("deezer", Answer.Songs(all.take(8)))
        val out = chain(tidal, deezer).run(seed, FakeMatcher(catalogue), 6, 14_000)
        assertEquals("429", out.tidal)
        assertEquals(1, tidal.calls)
        assertEquals("deezer", out.source)
        assertEquals(6, out.tracks.size)

        val tidal2 = FakeSource("tidal", Answer.RateLimited)
        val empty = FakeSource("deezer", Answer.Empty)
        val out2 = chain(tidal2, empty).run(seed.copy(recordingKey = "other"), FakeMatcher(catalogue), 6, 14_000)
        assertEquals("failed", out2.reason)
        assertFalse("a 429 must never prove a seed empty", out2.allEmpty)
    }

    @Test
    fun everySourceEmptyIsAllEmpty() = runBlocking {
        val out = chain(
            FakeSource("tidal", Answer.Empty), FakeSource("deezer", Answer.Empty),
            FakeSource("lb", Answer.Empty), FakeSource("local", Answer.Songs(listOf(Candidate("The Frogmen", null)))),
        ).run(seed, FakeMatcher(emptySet()), 6, 14_000)
        assertEquals("empty", out.reason)
        assertEquals("none", out.source)
        assertTrue(out.allEmpty)
    }

    @Test
    fun aFailedMatcherRunIsNotEmpty() = runBlocking {
        val out = chain(FakeSource("local", Answer.Songs(all.take(3))))
            .run(seed, FakeMatcher(emptySet(), failing = true), 6, 14_000)
        assertEquals("failed", out.reason)
        assertFalse(out.allEmpty)
    }

    @Test
    fun budgetStopsLaterSourcesAndKeepsWhatWasFound() = runBlocking {
        // Tidal answers after 12.5 s of a 14 s budget and its two searches take 0.6 s more: under minStepMs is left, so
        // nothing after it starts, and its two songs are kept.
        val tidal = FakeSource("tidal", Answer.Songs(all.take(2)), costMs = 12_500)
        val deezer = FakeSource("deezer", Answer.Songs(all.drop(2)))
        val out = chain(tidal, deezer).run(seed, FakeMatcher(catalogue, costMs = 300), 6, 14_000)
        assertEquals(0, deezer.calls)
        assertEquals("tidal", out.source)
        assertEquals(2, out.tracks.size)
        assertEquals("ok-partial", out.reason)

        clock = 0
        val slow = FakeSource("tidal", Answer.Empty, costMs = 13_500)
        val never = FakeSource("deezer", Answer.Songs(all))
        val out2 = chain(slow, never).run(seed.copy(recordingKey = "slow"), FakeMatcher(catalogue), 6, 14_000)
        assertEquals(0, never.calls)
        assertEquals("budget", out2.reason)
        assertFalse("running out of time must never prove a seed empty", out2.allEmpty)
    }

    @Test
    fun answersAreCachedPerSeedFailuresAreNot() = runBlocking {
        val cache = RadioSourceChain.AnswerCache({ clock }, ttlMs = 60_000, cap = 10)
        val tidal = FakeSource("tidal", Answer.Empty)
        chain(tidal, cache = cache).run(seed, FakeMatcher(catalogue), 6, 14_000)
        val again = chain(tidal, cache = cache).run(seed, FakeMatcher(catalogue), 6, 14_000)
        assertEquals("an empty answer is cached too", 1, tidal.calls)
        assertEquals("cached", again.tidal)
        assertTrue(again.allEmpty)

        val other = seed.copy(kind = Kind.ARTIST)
        chain(tidal, cache = cache).run(other, FakeMatcher(catalogue), 6, 14_000)
        assertEquals("the station kind is part of the key", 2, tidal.calls)

        clock += 61_000
        chain(tidal, cache = cache).run(seed, FakeMatcher(catalogue), 6, 14_000)
        assertEquals("expired after ttlMs", 3, tidal.calls)

        val limited = FakeSource("tidal", Answer.RateLimited)
        val s2 = seed.copy(recordingKey = "limited")
        chain(limited, cache = cache).run(s2, FakeMatcher(catalogue), 6, 14_000)
        chain(limited, cache = cache).run(s2, FakeMatcher(catalogue), 6, 14_000)
        assertEquals("a 429 is never cached", 2, limited.calls)
    }

    @Test
    fun nonCacheableSourceAlwaysRuns() = runBlocking {
        val cache = RadioSourceChain.AnswerCache({ clock })
        val local = object : RadioSourceChain.Source {
            override val name = "local"
            override val cacheable = false
            var calls = 0
            override suspend fun fetch(seed: Seed, budgetMs: Long): Answer { calls++; return Answer.Empty }
        }
        chain(local, cache = cache).run(seed, FakeMatcher(catalogue), 6, 14_000)
        chain(local, cache = cache).run(seed, FakeMatcher(catalogue), 6, 14_000)
        assertEquals(2, local.calls)
    }

    /**
     * Spends its whole budget on candidates the catalogue lacks and reports it as a timeout (failed), as SearchMatcher's
     * withTimeoutOrNull does; quick on a hit.
     */
    private inner class BudgetEatingMatcher(private val catalogue: Set<Candidate>) : RadioSourceChain.Matcher {
        override suspend fun match(candidates: List<Candidate>, want: Int, budgetMs: Long): MatchRun {
            val hits = candidates.filter { it in catalogue }.take(want)
            clock += if (hits.isEmpty()) budgetMs else 10
            return MatchRun(hits.map(::track), candidates.size, failed = hits.isEmpty())
        }
    }

    private val outside = (21..40).map(::song)
    private val library = (1..3).map(::song)

    @Test
    fun theLastSourceAlwaysGetsTheReserve() = runBlocking {
        val tidal = FakeSource("tidal", Answer.Songs(outside.take(10)))
        val deezer = FakeSource("deezer", Answer.Songs(outside.drop(10)))
        val local = FakeSource("local", Answer.Songs(library))
        val out = RadioSourceChain(
            listOf(tidal, deezer, local), RadioSourceChain.AnswerCache({ clock }), now = { clock }, random = Random(1),
            minStepMs = 1_000, reserveForLastMs = 4_000,
        ).run(seed, BudgetEatingMatcher(library.toSet()), want = 6, totalBudgetMs = 14_000)
        assertEquals(1, local.calls)
        assertEquals("local", out.source)
        assertEquals(3, out.tracks.size)
        assertEquals("ok-partial", out.reason)
        assertEquals("deezer was skipped for the reserve", 0, deezer.calls)
        assertTrue("the outside sources stopped by 10 s", clock <= 14_000)
    }

    @Test
    fun withoutAReserveTheLastSourceIsStarved() = runBlocking {
        val tidal = FakeSource("tidal", Answer.Songs(outside))
        val local = FakeSource("local", Answer.Songs(library))
        val out = chain(tidal, local).run(seed, BudgetEatingMatcher(library.toSet()), want = 6, totalBudgetMs = 14_000)
        assertEquals(0, local.calls)
        assertEquals("budget", out.reason)
        assertFalse(out.allEmpty)
    }

    @Test
    fun aSkipForTheReserveIsNeverEmpty() = runBlocking {
        val tidal = FakeSource("tidal", Answer.Songs(outside))
        val local = FakeSource("local", Answer.Empty)
        val out = RadioSourceChain(
            listOf(tidal, local), RadioSourceChain.AnswerCache({ clock }), now = { clock }, random = Random(1),
            minStepMs = 1_000, reserveForLastMs = 4_000,
        ).run(seed, BudgetEatingMatcher(emptySet()), want = 6, totalBudgetMs = 14_000)
        assertEquals(1, local.calls)
        assertFalse("tidal ran out of time, so nothing proves the seed empty", out.allEmpty)
    }
}
