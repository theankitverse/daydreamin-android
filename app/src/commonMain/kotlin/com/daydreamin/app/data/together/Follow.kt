package com.daydreamin.app.data.together

import com.daydreamin.app.data.model.Song

/** What the host is playing: [positionMs] into [song] at [atMs] (the server's clock, so every device means the same moment). */
data class HostNow(val song: Song?, val next: List<Song>, val positionMs: Long, val atMs: Long, val playing: Boolean) {
    fun positionAt(serverMs: Long) = if (playing) positionMs + (serverMs - atMs).coerceAtLeast(0) else positionMs
}

data class MineNow(val playId: String?, val positionMs: Long, val durationMs: Long, val playing: Boolean, val buffering: Boolean)

sealed interface Step {
    data object Nothing : Step
    data class Load(val song: Song) : Step
    data class Seek(val toMs: Long) : Step
    data object Play : Step
    data object Pause : Step
}

/** Closer than this isn't heard as apart, and jumping for less would itself be heard. */
internal const val CLOSE_ENOUGH_MS = 1_500L

/** What a listener's player has to do now to be where the host is. */
fun followStep(host: HostNow, mine: MineNow, serverMs: Long): Step {
    val song = host.song ?: return Step.Nothing
    val at = host.positionAt(serverMs)
    val length = song.duration * 1000L
    if (mine.playId != song.playId) {
        // Already on the host's next song, with the host's about to end: a moment ahead, not lost.
        val ending = length > 0 && at > length - 6_000
        return if (ending && mine.playId != null && mine.playId == host.next.firstOrNull()?.playId) Step.Nothing else Step.Load(song)
    }
    if (mine.buffering) return Step.Nothing
    val end = mine.durationMs.takeIf { it > 0 } ?: length
    val apart = kotlin.math.abs(mine.positionMs - at) > CLOSE_ENOUGH_MS && (end <= 0 || at < end - 2_000)
    return when {
        !host.playing && mine.playing -> Step.Pause
        host.playing && !mine.playing -> if (end > 0 && at >= end) Step.Nothing else Step.Play
        apart -> Step.Seek(at)
        else -> Step.Nothing
    }
}
