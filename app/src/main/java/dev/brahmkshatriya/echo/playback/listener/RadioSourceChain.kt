package dev.brahmkshatriya.echo.playback.listener

import dev.brahmkshatriya.echo.common.models.Track
import kotlin.random.Random

/**
 * [2026-12-06] THE SOURCE ORDER BEHIND RadioFallback, kept free of Android, OkHttp and the extension API so
 * app/src/test can drive it with fake sources and a fake clock (RadioSourceChainTest).
 *
 * Sources run in the order given (RadioFallback: Tidal, Deezer public, ListenBrainz, local fill). Each one's
 * candidates go through the matcher, which turns them into the playing extension's own tracks, and the chain stops
 * once [want] tracks are matched. A source that FAILS (an error, a timeout, a 429) is passed over at once, never
 * waited on or retried: the next source is the retry. A source that answers EMPTY is passed over too, and only a run
 * in which every source answered (none failed, the budget never ran out) can report [Outcome.allEmpty], which is
 * what PlayerRadio's empty-seed memory and the empty-radio message act on.
 *
 * ONE DEADLINE FOR THE WHOLE CHAIN, as before (RadioFallback.TOTAL_BUDGET_MS): a step with under [minStepMs] left is
 * not started, and that counts as a failure, not as empty.
 */
internal class RadioSourceChain(
    private val sources: List<Source>,
    private val cache: AnswerCache,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val minStepMs: Long = 1_000L,
    /**
     * [2026-12-06] Time kept back for the LAST source (RadioFallback: the local fill): every earlier source, its fetch and its
     * matching, gets the deadline less this, so the last one always gets its turn while the library has songs (the user's
     * requirement). An OpenGonic station spent all 14 s on Tidal's and Deezer's candidates and ended empty
     * (RADIOFB 2026-12-06, reason=budget) although the seed artist had songs in the library.
     */
    private val reserveForLastMs: Long = 0L,
) {

    enum class Kind { TRACK, ARTIST }

    /** What the chain looks up. [recordingKey] keys the answer cache; [lookupArtists] is the full name, then its parts. */
    data class Seed(
        val artist: String,
        val title: String,
        val isrc: String?,
        val album: String?,
        val recordingKey: String,
        val kind: Kind,
        val lookupArtists: List<String> = listOf(artist),
    )

    /**
     * One proposal. [title] null means "songs by this artist" (ListenBrainz and the local fill), taking up to
     * [perArtist] of them; [album] narrows that to one album (the local fill's second query).
     */
    data class Candidate(
        val artist: String,
        val title: String?,
        val isrc: String? = null,
        val album: String? = null,
        val perArtist: Int = 1,
    )

    sealed interface Answer {
        data class Songs(val list: List<Candidate>) : Answer
        data object Empty : Answer
        data object RateLimited : Answer
        data class Failed(val reason: String) : Answer
    }

    interface Source {
        /** tidal | deezer | lb | local: the src= and tidal= values on the RADIOFB line. */
        val name: String
        /**
         * False when the source cannot run in this build (Tidal without credentials): skipped, not a failure.
         * [2026-12-24] Or for the rest of this run of the app: Deezer's public API once it has said access is closed.
         */
        val enabled: Boolean get() = true
        /** False for the local fill, whose answer is fixed and costs no request. */
        val cacheable: Boolean get() = true
        suspend fun fetch(seed: Seed, budgetMs: Long): Answer
    }

    /**
     * [failed]: the matcher's own time ran out, or a search or lookup threw, so a zero is not a proven zero.
     * [stuck] [2026-12-07]: the matcher returned well after its own timeout (RadioFallback.STUCK_GRACE_MS), so a search was
     * still running when the timeout fired. The chain stops there, as for [noSearchClient]; see run.
     */
    class MatchRun(
        val matched: List<Track>, val searched: Int, val failed: Boolean,
        val noSearchClient: Boolean = false, val stuck: Boolean = false,
    )

    fun interface Matcher {
        suspend fun match(candidates: List<Candidate>, want: Int, budgetMs: Long): MatchRun
    }

    /**
     * [source] names the sources that added songs, joined with "+", or "none". [tidal]: off, ok, empty, 429, err or
     * cached (answered from [AnswerCache]). [reason]: ok, ok-partial, empty, failed, budget or no-search-client.
     */
    class Outcome(
        val tracks: List<Track>,
        val source: String,
        val reason: String,
        val candidates: Int,
        val searched: Int,
        val tidal: String,
        val allEmpty: Boolean,
        /** [2026-12-24] Stopped short of [run]'s want by a failed source or matcher, or by the budget: not a full answer. */
        val cutShort: Boolean,
    )

    suspend fun run(seed: Seed, matcher: Matcher, want: Int, totalBudgetMs: Long): Outcome {
        val started = now()
        fun left() = totalBudgetMs - (now() - started)
        val matched = mutableListOf<Track>()
        val answered = mutableListOf<String>()
        var anyFailed = false
        var budgetHit = false
        var noSearchClient = false
        var candidates = 0
        var searched = 0
        var tidal = "off"
        for ((index, source) in sources.withIndex()) {
            if (matched.size >= want) break
            if (!source.enabled) continue
            // Earlier sources stop short of the reserve; a skip for it is still a budget stop, not an empty answer.
            fun mine() = if (index < sources.lastIndex) left() - reserveForLastMs else left()
            if (mine() < minStepMs) { budgetHit = true; if (index < sources.lastIndex) continue else break }
            val cached = if (source.cacheable) cache.get(source.name, seed) else null
            val answer = cached ?: source.fetch(seed, mine()).also {
                if (source.cacheable) cache.put(source.name, seed, it)
            }
            if (source.name == TIDAL) tidal = when {
                cached != null -> "cached"
                answer is Answer.Songs -> "ok"
                answer is Answer.Empty -> "empty"
                answer is Answer.RateLimited -> "429"
                else -> "err"
            }
            val songs = when (answer) {
                is Answer.Songs -> answer.list
                Answer.Empty -> continue
                Answer.RateLimited, is Answer.Failed -> { anyFailed = true; continue }
            }
            if (songs.isEmpty()) continue
            if (mine() < minStepMs) { budgetHit = true; if (index < sources.lastIndex) continue else break }
            val run = matcher.match(songs.shuffled(random), want - matched.size, mine())
            candidates += songs.size
            searched += run.searched
            if (run.failed) anyFailed = true
            val new = run.matched.filter { t -> matched.none { it.id == t.id } }
            if (new.isNotEmpty()) answered += source.name
            matched += new
            // No search client: no later source can be matched either, so stop. Not a failure: it is permanent.
            if (run.noSearchClient) { noSearchClient = true; break }
            // [2026-12-07] A search that outlived its timeout means the extension is not honouring cancellation, so every
            // later source's searches would queue behind it or pile onto it. Stop; the run is failed (run.failed is set
            // too), so the empty-seed memory does not record it. A matcher that only ran out of time while its searches
            // kept finishing is NOT stuck, and the later sources still run: that is the Dec 6 OpenGonic case the local
            // fill's reserve exists for (reserveForLastMs).
            if (run.stuck) break
        }
        val kept = matched.take(want)
        val cutShort = kept.size < want && (anyFailed || budgetHit)
        val reason = when {
            kept.size >= want -> "ok"
            kept.isNotEmpty() -> "ok-partial"
            noSearchClient -> "no-search-client"
            budgetHit -> "budget"
            anyFailed -> "failed"
            else -> "empty"
        }
        return Outcome(
            tracks = kept,
            source = answered.joinToString("+").ifEmpty { "none" },
            reason = reason,
            candidates = candidates,
            searched = searched,
            tidal = tidal,
            allEmpty = kept.isEmpty() && !anyFailed && !budgetHit,
            cutShort = cutShort,
        )
    }

    /**
     * Each source's answer per (source, station kind, seed recording), EMPTY ANSWERS INCLUDED, so a repeat station
     * spends no Tidal quota and no Deezer or MetaBrainz request. Failures are never stored: the next station retries.
     * [ttlMs] 24 h and [cap] 100 seeds (least recently used dropped first) are the user-approved plan; the candidates
     * are re-shuffled on every use (run), so a repeat station still varies. In memory only.
     */
    class AnswerCache(
        private val now: () -> Long = System::currentTimeMillis,
        private val ttlMs: Long = 24 * 60 * 60 * 1000L,
        private val cap: Int = 100,
    ) {
        private val map = object : LinkedHashMap<String, Pair<Long, Answer>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Answer>>) = size > cap
        }

        private fun key(source: String, seed: Seed) = "$source\u0000${seed.kind}\u0000${seed.recordingKey}"

        fun get(source: String, seed: Seed): Answer? = synchronized(map) {
            val k = key(source, seed)
            val (at, answer) = map[k] ?: return null
            if (now() - at > ttlMs) { map.remove(k); return null }
            answer
        }

        fun put(source: String, seed: Seed, answer: Answer) {
            if (answer !is Answer.Songs && answer !is Answer.Empty) return
            synchronized(map) { map[key(source, seed)] = now() to answer }
        }
    }

    companion object {
        const val TIDAL = "tidal"

        /**
         * The user's order: Tidal, Deezer's public API, ListenBrainz, the local fill. Deezer's public API is left out when
         * [deezerPlays] (Deezer is the playing extension, directly or through Unified): the fallback runs only after Deezer's
         * own radio came back empty, and the public artist radio is the same data.
         */
        fun order(tidal: Source, deezer: Source, listenBrainz: Source, local: Source, deezerPlays: Boolean) =
            listOfNotNull(tidal, deezer.takeUnless { deezerPlays }, listenBrainz, local)
    }
}
