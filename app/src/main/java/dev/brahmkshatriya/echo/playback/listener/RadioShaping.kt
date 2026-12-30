package dev.brahmkshatriya.echo.playback.listener

/**
 * [2026-12-06] SHAPING EVERY RADIO APPEND, FOR EVERY EXTENSION: artist spacing, no song twice in a queue, and the weak
 * top-up test. Pure, so RadioShapingTest drives it without a player; PlayerRadio.appendDeduped and PlayerRadio.play
 * call it. Only the FILTER AND ORDER of an append change - the stale-queue drop, seedKeys, the queue-tail dedup and
 * LateAppendResume.onAppended are untouched, in appendDeduped where they were.
 */
internal object RadioShaping {
    /** No artist twice within this many consecutive songs (3 others between), counting the live queue's tail. */
    const val ARTIST_GAP = 4

    /** Song keys kept per queue for the no-repeat rule; the oldest go first past this. */
    const val SESSION_CAP = 2_000

    /** A top-up adding fewer than this, with no continuation, is weak (see [isWeak]). */
    const val WEAK_MIN = 5

    /**
     * The extra a page's first song may carry naming the seeds it was built from, printed as the append line's seeds=
     * field. Written by DeezerRadioClient (its SEED_STAMP, the same string: the app cannot depend on that module);
     * any other extension may write it too. Absent: no field.
     */
    const val RADIO_SEEDS_EXTRA = "radio_seeds"

    // [2026-12-30] RadioMatch.once: a name written twice is that artist.
    fun artistKey(name: String?): String = name?.let(RadioMatch::once)?.trim()?.lowercase().orEmpty()

    class Spaced<T>(val items: List<T>, val moved: Int, val pushed: Int)

    /**
     * [items] reordered so no artist comes within [gap] songs of its last appearance, with [tail] (the artists of the
     * queue's last songs, oldest first) counted as already placed. STABLE AND LOSSLESS: a song that would break the
     * rule waits and goes in at the first place it fits; songs that never fit keep their order at the end; nothing is
     * dropped. So the first song of a fresh queue (an empty [tail]) always stays first - the seed-first order of an
     * explicit station (DeezerRadioClient's front-load, PlayerCallback.trackRadio's index 0) survives.
     * [pushedArtists] (StationLearning: skipped early) go after everything else. A blank artist is never held back.
     * [moved]: songs that waited. [pushed]: songs sent to the end for a skipped artist.
     */
    fun <T> space(
        items: List<T>,
        artistOf: (T) -> String,
        tail: List<String>,
        pushedArtists: Set<String> = emptySet(),
        gap: Int = ARTIST_GAP,
    ): Spaced<T> {
        val window = (gap - 1).coerceAtLeast(0)
        val recent = ArrayDeque(tail.takeLast(window))
        val (later, main) = items.partition { artistOf(it).let { a -> a.isNotEmpty() && a in pushedArtists } }
        val out = ArrayList<T>(items.size)
        val waiting = ArrayList<T>()
        var moved = 0
        fun fits(t: T) = artistOf(t).let { a -> a.isEmpty() || a !in recent }
        fun place(t: T) {
            out += t
            recent.addLast(artistOf(t))
            while (recent.size > window) recent.removeFirst()
        }
        fun drain() {
            var i = 0
            while (i < waiting.size) {
                if (fits(waiting[i])) { place(waiting.removeAt(i)); i = 0 } else i++
            }
        }
        for (t in main) {
            drain()
            if (fits(t)) place(t) else { waiting += t; moved++ }
        }
        drain()
        out += waiting
        out += later
        return Spaced(out, moved, later.size)
    }

    /**
     * Not thin (PlayerRadio.isThin, unchanged and still the only test for the fan-out and the empty-seed memory), but
     * still under [WEAK_MIN] songs from a station with NO continuation. Requires the station to be spent for the same
     * reason isThin's note gives: a healthy station appends small pages WITH a continuation, and counting those would
     * fire the fallback on working stations.
     */
    fun isWeak(appended: Int, exhausted: Boolean, failed: Boolean): Boolean =
        !failed && exhausted && appended >= 2 && appended < WEAK_MIN

    /**
     * Every song key (PlayerRadio's dedupKeys) seen in one queue: appended by a station or played. A new queue epoch
     * starts it empty. Bounded at [cap], oldest first out. Thread-safe.
     */
    class SessionKeys(private val cap: Int = SESSION_CAP) {
        private var epoch = Long.MIN_VALUE
        private val keys = LinkedHashSet<String>()

        private fun at(e: Long) {
            if (e != epoch) { epoch = e; keys.clear() }
        }

        @Synchronized fun containsAny(e: Long, k: Collection<String>): Boolean { at(e); return k.any { it in keys } }

        @Synchronized fun addAll(e: Long, k: Collection<String>) {
            at(e)
            for (key in k) { keys.remove(key); keys.add(key) }
            while (keys.size > cap) keys.remove(keys.first())
        }

        @Synchronized fun size(e: Long): Int { at(e); return keys.size }
    }
}
