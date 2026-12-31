package com.daydreamin.app.player

import com.daydreamin.app.data.model.Song

/**
 * Repeat all: the list goes round. A song that's been played goes to the end of Up Next, so that
 * after the last one the first comes again. Turned off, what it had put there goes away.
 */
internal class GoingRound {
    private val passed = ArrayList<Song>()
    private val again = HashSet<String>()

    /** You picked something new to play: nothing before it belongs to this list. */
    fun newList() { passed.clear(); again.clear() }

    /** [song] has been played; Up Next from here on. */
    fun left(song: Song, queue: List<Song>, repeatAll: Boolean): List<Song> {
        passed.removeAll { it.playId == song.playId }
        if (passed.size >= LIMIT) passed.removeAt(0)
        passed += song
        if (!repeatAll || queue.any { it.playId == song.playId }) return queue
        again += song.playId
        return queue + song
    }

    /** The setting changed while [current] plays; Up Next from here on. */
    fun turned(on: Boolean, current: Song?, queue: List<Song>): List<Song> {
        if (!on) return queue.filterNot { it.playId in again }.also { again.clear() }
        val back = passed.filter { p -> p.playId != current?.playId && queue.none { it.playId == p.playId } }
        again += back.map { it.playId }
        return queue + back
    }

    private companion object { const val LIMIT = 500 }
}
