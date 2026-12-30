package dev.brahmkshatriya.echo.playback.listener

import dev.brahmkshatriya.echo.common.models.Track

/**
 * [2026-12-30] THE SONG A RADIO STARTED FROM, SUNG BY OTHERS (a cover): it stays in the mix, but not near the start, and never two next
 * to each other (the user's rule; 1219, Sweet Caroline by Elvis Presley, then by Neil Diamond). At least [AFTER] other songs play
 * between the starting song and a cover, or as many as there are. Nothing is dropped, and only covers are moved: other songs
 * keep their order, apart from RadioShaping.space. The title is RadioMatch.dedupTitleKey, the duplicate check's.
 * Pure, so RadioCoversTest drives it. PlayerRadio.appendDeduped calls it for the queue, StationSongs for a station's own list.
 */
internal object RadioCovers {
    /** Other songs between the starting song and a cover of it. */
    const val AFTER = 10

    class Arranged<T>(val items: List<T>, val moved: Int, val pushed: Int, val early: List<T>)

    /** The title key, or null for a title that is not compared. */
    fun titleOf(song: Track): String? = RadioMatch.dedupTitleKey(song.title).ifBlank { null }

    /**
     * [items] in the order they are to play, artists spaced by RadioShaping.space ([artistOf], [tail], [pushedArtists] are its own).
     * [behind]: how many other songs are queued behind the starting song already. [coverLast]: the song the items go behind is the
     * starting song or a cover of it.
     * [queued]: covers that are in the queue but still too early, to be placed among the items; what cannot move comes first.
     * [Arranged.early]: covers that still have fewer than [AFTER] songs before them, because there are no more.
     */
    fun <T> arrange(
        items: List<T>, artistOf: (T) -> String, isCover: (T) -> Boolean, behind: Int = 0, tail: List<String> = emptyList(),
        pushedArtists: Set<String> = emptySet(), coverLast: Boolean = false, queued: List<T> = emptyList(),
    ): Arranged<T> {
        val songs = ArrayList<T>(items.size)
        // A cover, and how many of the songs came before it.
        val covers = queued.mapTo(ArrayList()) { it to 0 }
        for (t in items) if (isCover(t)) covers += t to songs.size else songs += t
        val spaced = RadioShaping.space(songs, artistOf, tail, pushedArtists)
        if (covers.isEmpty()) return Arranged(spaced.items, spaced.moved, spaced.pushed, emptyList())

        val others = spaced.items
        val n = others.size
        val gap = RadioShaping.ARTIST_GAP - 1
        fun fits(cover: T, slot: Int): Boolean {
            val artist = artistOf(cover)
            return artist.isEmpty() || (slot - gap until slot + gap).none { i ->
                (if (i < 0) tail.getOrNull(tail.size + i) else others.getOrNull(i)?.let(artistOf)) == artist
            }
        }
        // A cover's slot is the number of other songs before it. One cover per slot, so there is always a song between two.
        val first = if (coverLast) minOf(1, n) else 0
        val wanted = covers.map { (cover, place) ->
            val slot = if (artistOf(cover).let { it.isNotEmpty() && it in pushedArtists }) n else maxOf(place, AFTER - behind)
            Triple(cover, place, slot.coerceAtMost(n))
        }.sortedBy { it.third }
        val slots = IntArray(wanted.size)
        var next = first
        wanted.forEachIndexed { i, (cover, _, slot) ->
            val from = maxOf(slot, next)
            slots[i] = (from..n).firstOrNull { fits(cover, it) } ?: from
            next = slots[i] + 1
        }
        // Past the end: the last cover ends the list and those before it move up, still one song apart as long as there are songs.
        var most = n
        for (i in slots.indices.reversed()) {
            slots[i] = slots[i].coerceAtMost(most).coerceAtLeast(first)
            most = slots[i] - 1
        }
        val out = ArrayList<T>(n + wanted.size)
        var c = 0
        for (slot in 0..n) {
            while (c < wanted.size && slots[c] == slot) out += wanted[c++].first
            if (slot < n) out += others[slot]
        }
        return Arranged(
            out, spaced.moved + wanted.indices.count { slots[it] > wanted[it].second }, spaced.pushed,
            wanted.indices.filter { slots[it] + behind < AFTER }.map { wanted[it].first },
        )
    }

    /** The rule alone, for a station's own list with nothing queued: artists are not spaced there. Handed the list page by page. */
    class Pages(private val seed: Track) {
        class Seen(val others: Int, val coverLast: Boolean)

        private val title = titleOf(seed)

        fun start(seedShown: Boolean) = Seen(0, seedShown)

        // The seed itself, when the station has it, is no cover.
        private fun isCover(song: Track) = titleOf(song) == title && !PlayerRadio.isSameSong(song, seed)

        fun next(songs: List<Track>, seen: Seen): Pair<List<Track>, Seen> {
            if (title == null) return songs to seen
            val out = arrange(songs, { "" }, ::isCover, seen.others, coverLast = seen.coverLast).items
            return out to Seen(seen.others + out.count { !isCover(it) }, if (out.isEmpty()) seen.coverLast else isCover(out.last()))
        }
    }

    /** What one queue needs to remember; a new queue epoch starts it empty. Main thread only. */
    class InQueue {
        private var epoch = Long.MIN_VALUE
        private var known = false
        private var start: Track? = null
        private val early = HashMap<String, Int>()

        private fun at(e: Long) {
            if (e != epoch) { epoch = e; known = false; start = null; early.clear() }
        }

        /**
         * The song this queue's radio started from. [find] is asked at the radio's first songs only: a later top-up can make a
         * new station from another song, whose title is not held back.
         */
        fun startOf(e: Long, find: () -> Track?): Track? {
            at(e)
            if (!known) { start = find(); known = true }
            return start
        }

        /** [behind]: the songs now behind it. More than when it was placed: the user has moved it, and it stays. */
        fun isEarly(e: Long, song: Track, behind: Int): Boolean { at(e); return early[song.id].let { it != null && behind <= it } }

        fun placed(e: Long, song: Track, isEarly: Boolean, behind: Int) {
            at(e)
            if (isEarly) early[song.id] = behind else early.remove(song.id)
        }
    }
}
