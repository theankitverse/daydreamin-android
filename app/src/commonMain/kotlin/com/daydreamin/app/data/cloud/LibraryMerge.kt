package com.daydreamin.app.data.cloud

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.HISTORY_LIMIT
import com.daydreamin.app.data.prefs.Playlist
import com.daydreamin.app.data.recommend.SavedVibe
import kotlinx.serialization.Serializable

/** What travels between your devices. */
@Serializable
data class SyncedLibrary(
    val likes: List<Song> = emptyList(),
    val history: List<Song> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val vibes: List<SavedVibe> = emptyList(),
)

/**
 * Brings two devices' changes together, given what both last agreed on ([base]). Something in base
 * but missing on one side was removed there, so it goes; something on one side only is new, so it
 * stays. With nothing agreed on yet (a first sign-in) nothing is ever removed.
 */
fun merge(base: SyncedLibrary, mine: SyncedLibrary, theirs: SyncedLibrary) = SyncedLibrary(
    likes = mergeList(base.likes, mine.likes, theirs.likes, { it.playId }),
    history = mergeList(base.history, mine.history, theirs.history, { it.playId }, newestFirst = true).take(HISTORY_LIMIT),
    playlists = mergeList(base.playlists, mine.playlists, theirs.playlists, { it.id }, both = ::mergePlaylist),
    vibes = mergeList(base.vibes, mine.vibes, theirs.vibes, { it.id }, newestFirst = true) { _, a, b -> if (b.madeAtMs > a.madeAtMs) b else a }
        .sortedByDescending { it.madeAtMs }.take(20),
)

private fun mergePlaylist(base: Playlist?, mine: Playlist, theirs: Playlist): Playlist {
    fun <T> pick(of: (Playlist) -> T): T = if (base != null && of(mine) == of(base)) of(theirs) else of(mine)
    return mine.copy(
        name = pick { it.name }, sourceUrl = pick { it.sourceUrl }, author = pick { it.author }, coverUrl = pick { it.coverUrl },
        songs = mergeList(base?.songs.orEmpty(), mine.songs, theirs.songs, { it.playId }),
    )
}

private fun <T> mergeList(
    base: List<T>, mine: List<T>, theirs: List<T>, key: (T) -> String, newestFirst: Boolean = false,
    both: (base: T?, mine: T, theirs: T) -> T = { _, a, _ -> a },
): List<T> {
    if (mine == base) return theirs
    if (theirs == base || theirs == mine) return mine
    val was = base.associateBy(key); val a = mine.associateBy(key); val b = theirs.associateBy(key)
    fun merged(k: String): T? {
        val old = was[k]; val x = a[k]; val y = b[k]
        return when {
            x != null && y != null -> when { x == y || y == old -> x; x == old -> y; else -> both(old, x, y) }
            // Removed on one side: it goes, unless the other side has changed it since.
            old != null -> (x ?: y)?.takeIf { it != old }
            else -> x ?: y
        }
    }
    val added = theirs.map(key).filter { it !in a && it !in was }
    val restored = theirs.map(key).filter { it !in a && it in was }
    val order = if (newestFirst) { val (fresh, rest) = mine.map(key).partition { it !in was }; fresh + added + rest + restored } else mine.map(key) + restored + added
    return order.distinct().mapNotNull(::merged)
}
