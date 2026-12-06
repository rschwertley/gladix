package dev.brahmkshatriya.echo.playback.listener

/**
 * [2026-12-06] WHAT A STATION LEARNS WHILE IT PLAYS, per queue (a new queue epoch forgets it). Pure, with an injected
 * clock, for StationLearningTest; PlayerRadio holds one and PlayerCallback feeds it.
 *
 * SKIPS. Only the user's: PlayerCallback.onPlayerCommandRequest sees a skip-next command from a controller (the app's
 * own next button through its MediaBrowser, Android Auto, the notification, a headset). The app's own skips call the
 * player directly and never pass through there - the error skip, StuckPlayerDetector, the Oct 3 stall hold, TV radio,
 * LateAppendResume, the crossfade handoff. A skip is EARLY under [EARLY_MS] and under half the song. An early skip
 * pushes that artist to the end of every append for [PUSH_MS]; [DROP_AFTER] early skips of one artist in that time
 * drop it from appends instead. A late skip is recorded as such and changes nothing.
 *
 * LIKES. A thumbs-up on a station song (PlayerCallback.applyRating) queues it as a seed: the next top-up asks the
 * song's extension for a station from it and appends some of it (PlayerRadio.appendLikedSeeds). Each like is used once;
 * at most [LIKE_CAP] wait.
 */
internal class StationLearning<T>(private val now: () -> Long = System::currentTimeMillis) {

    companion object {
        const val EARLY_MS = 30_000L
        const val PUSH_MS = 20 * 60_000L
        const val DROP_AFTER = 2
        const val LIKE_CAP = 5

        fun isEarly(positionMs: Long, durationMs: Long): Boolean =
            positionMs in 0 until EARLY_MS && (durationMs <= 0 || positionMs * 2 < durationMs)
    }

    class Like<L>(val clientId: String, val track: L)

    private var epoch = Long.MIN_VALUE
    private val skips = HashMap<String, MutableList<Long>>()
    private val likes = ArrayDeque<Like<T>>()

    private fun at(e: Long) {
        if (e != epoch) { epoch = e; skips.clear(); likes.clear() }
    }

    private fun live(artist: String): List<Long> {
        val list = skips[artist] ?: return emptyList()
        val cutoff = now() - PUSH_MS
        list.removeAll { it < cutoff }
        if (list.isEmpty()) skips.remove(artist)
        return list
    }

    /** An early skip of [artist] (RadioShaping.artistKey). Returns the early skips of it now counting. */
    @Synchronized fun onEarlySkip(e: Long, artist: String): Int {
        at(e)
        if (artist.isEmpty()) return 0
        skips.getOrPut(artist) { mutableListOf() }.add(now())
        return live(artist).size
    }

    /** Artists with one early skip in [PUSH_MS]: sent to the end of appends. */
    @Synchronized fun pushed(e: Long): Set<String> {
        at(e)
        return skips.keys.toList().filter { live(it).size in 1 until DROP_AFTER }.toSet()
    }

    /** Artists with [DROP_AFTER] or more early skips in [PUSH_MS]: left out of appends. */
    @Synchronized fun dropped(e: Long): Set<String> {
        at(e)
        return skips.keys.toList().filter { live(it).size >= DROP_AFTER }.toSet()
    }

    @Synchronized fun onLike(e: Long, clientId: String, track: T) {
        at(e)
        likes.addLast(Like(clientId, track))
        while (likes.size > LIKE_CAP) likes.removeFirst()
    }

    /** The waiting likes, oldest first, each handed out once. */
    @Synchronized fun takeLikes(e: Long): List<Like<T>> {
        at(e)
        val out = likes.toList()
        likes.clear()
        return out
    }
}
