package dev.brahmkshatriya.echo.extension.clients

import kotlin.math.ceil
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * [2026-12-06] HOW A PLAYLIST OR ALBUM STATION CHOOSES ITS SEEDS AND WHERE THEY PLAY, kept free of the gateway so
 * RadioSeedsTest can drive it. DeezerRadioClient does the fetching.
 *
 * WHY POSITIONS AND NOT THE WHOLE LIST. Seeds used to come from the playlist's inline SONGS, asked for with nb = the
 * playlist's song count. Top-ups built the playlist with no count, so nb was null, and the gateway then answers only
 * the first 10 songs (PC probe 2026-12-06, probe6.log: 10 of 436 with nb null or absent, 436 with nb 436): every
 * top-up seeded from the playlist's first 10 songs. Asking for the whole list instead is what the Dec 5 Fire TV ANR
 * (Crashlytics db925213) came from. So the count comes from the header (nb 0), and only a [WINDOW] of songs is read at
 * each chosen position.
 *
 * [seedCount]: the square root of the song count, between [MIN_SEEDS] and [MAX_SEEDS] (16 songs 4, 30 songs 6, 92 songs
 * 10, 144 and up 12). The cap is because each seed is one radio.getUpNext call.
 * [positions]: one random spot in each of n equal slices, so the seeds cover the whole playlist.
 * [pick]: liked songs are [LIKED_WEIGHT] times as likely as others within each window - a weight, not the override of
 * the old pick, where 8 or more liked songs in a playlist meant only liked songs were ever seeds.
 * [frontLoad]: included seed songs (explicit playlist or album radio, include_seeds) play at queue slots 0, 2, 5, 9,
 * 14, ... - the station starts with a playlist song and drifts to new music. A top-up includes [includedOnTopUp] of them.
 */
internal object RadioSeeds {
    const val MIN_SEEDS = 4
    const val MAX_SEEDS = 12
    const val WINDOW = 3
    const val LIKED_WEIGHT = 3

    fun seedCount(songs: Int): Int =
        if (songs <= 0) 0 else ceil(sqrt(songs.toDouble())).toInt().coerceIn(MIN_SEEDS, MAX_SEEDS).coerceAtMost(songs)

    /** Window starts, one per slice, each clamped so a whole [WINDOW] fits. Ascending; may repeat in tiny lists. */
    fun positions(songs: Int, n: Int, random: Random): List<Int> {
        if (songs <= 0 || n <= 0) return emptyList()
        val size = songs.toDouble() / n
        return (0 until n).map { i ->
            val lo = (i * size).toInt()
            val hi = (((i + 1) * size).toInt() - 1).coerceAtLeast(lo)
            random.nextInt(lo, hi + 1).coerceAtMost((songs - WINDOW).coerceAtLeast(0))
        }
    }

    /** One item from [window], liked items weighted [LIKED_WEIGHT] to 1. */
    fun <T> pick(window: List<T>, isLiked: (T) -> Boolean, random: Random): T? {
        if (window.isEmpty()) return null
        val weights = window.map { if (isLiked(it)) LIKED_WEIGHT else 1 }
        var r = random.nextInt(weights.sum())
        window.forEachIndexed { i, item ->
            r -= weights[i]
            if (r < 0) return item
        }
        return window.last()
    }

    /** Queue slots for [count] included seeds: 0, 2, 5, 9, 14 (each gap one longer than the last). */
    fun frontLoadSlots(count: Int): List<Int> {
        val out = ArrayList<Int>(count)
        var slot = 0
        var gap = 2
        repeat(count) {
            out += slot
            slot += gap
            gap++
        }
        return out
    }

    /** [seeds] at [frontLoadSlots], [rest] in order around them; slots past the end go last, in order. */
    fun <T> frontLoad(seeds: List<T>, rest: List<T>): List<T> {
        val slots = frontLoadSlots(seeds.size)
        val out = ArrayList<T>(seeds.size + rest.size)
        var s = 0
        var r = 0
        while (s < seeds.size || r < rest.size) {
            if (s < seeds.size && (out.size == slots[s] || r >= rest.size)) out += seeds[s++]
            else out += rest[r++]
        }
        return out
    }

    /** How many seed songs a top-up page includes: about a quarter of the seeds, at least one. */
    fun includedOnTopUp(seeds: Int): Int = if (seeds <= 0) 0 else ((seeds + 3) / 4).coerceAtLeast(1)

    /** [count] items spread evenly over [list] (first, ..., last), for the top-up's included seeds. */
    fun <T> spread(list: List<T>, count: Int): List<T> {
        if (count <= 0 || list.isEmpty()) return emptyList()
        if (count >= list.size) return list
        return (0 until count).map { list[it * list.size / count] }
    }
}
