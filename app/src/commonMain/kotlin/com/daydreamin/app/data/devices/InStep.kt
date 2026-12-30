package com.daydreamin.app.data.devices

import com.daydreamin.app.data.model.Song
import kotlin.math.abs

/** Where a player is against the server's clock (position minus time): steady while a song plays, whoever asks and whenever. The middle of the last few readings, as single ones jitter. */
class Steady(private val size: Int = 8) {
    private val last = ArrayDeque<Long>()
    fun add(offset: Long) { if (last.size == size) last.removeFirst(); last.addLast(offset) }
    fun reset() = last.clear()
    val count: Int get() = last.size
    val middle: Long? get() = if (last.isEmpty()) null else last.sorted()[last.size / 2]
}

/** What the leading device plays. [positionMs] into [song] at [atMs] on the server's clock; [wants] but not [playing] is still loading. */
data class LeadNow(val song: Song?, val positionMs: Long, val atMs: Long, val playing: Boolean, val wants: Boolean) {
    fun positionAt(serverMs: Long) = if (playing) positionMs + (serverMs - atMs) else positionMs
}

/** This device's player, at [serverMs]. [heardMs] is null while the song on screen isn't loaded. */
data class MeNow(val playId: String?, val heardMs: Long?, val durationMs: Long, val playing: Boolean, val wants: Boolean, val buffering: Boolean, val queue: List<String>, val serverMs: Long)

sealed interface Act {
    data object Nothing : Act
    /** You did something on this device: it leads from here, and the others follow. */
    data class TakeOver(val why: String) : Act
    data class Load(val song: Song) : Act
    /** The song that comes next here anyway: over to it without loading. */
    data object Next : Act
    data class SetQueue(val songs: List<Song>) : Act
    data object Play : Act
    data object Pause : Act
    data class Seek(val toMs: Long) : Act
    data class Align(val byMs: Long) : Act
}

/**
 * Keeps one device in step with the one that leads, asked a few times a second what to do. It also
 * tells its own doing from yours: anything it didn't cause (a pause, a skip, another song, a drag of
 * the timeline) is you, and then this device takes the lead.
 */
class Follower {
    private val steady = Steady()
    private var wants: Boolean? = null
    private var song: String? = null
    private var queue: List<String> = emptyList()
    private var queueSet: List<Song>? = null
    private var before: MeNow? = null
    private var quietUntil = 0L
    private var loadedAt = 0L
    private var heardIt = false
    private var movedOnAt = 0L
    private var tries = HashMap<String, Int>()
    /** How long a seek takes to be heard here, learned as it goes. */
    private var seekTakes = 300L
    private var sought = false

    /** How far behind the lead this device is; null until it's known. */
    var behindMs: Long? = null
        private set

    private fun quiet(now: Long, ms: Long) { quietUntil = maxOf(quietUntil, now + ms); steady.reset() }

    /** [trimMs]: this device's own correction, set by ear. */
    fun step(lead: LeadNow, leadQueue: List<Song>, me: MeNow, trimMs: Long = 0): Act {
        val now = me.serverMs
        val was = before.also { before = me }
        val at = lead.positionAt(now)
        val target = lead.song ?: return Act.Nothing
        // Asleep, or stuck, for a while: what changed meanwhile isn't anything you just did.
        if (was == null || now - was.serverMs !in 0..2_500) { wants = null; song = null; quiet(now, 0) }
        val calm = now >= quietUntil

        if (calm && was != null && heardIt && song != null) {
            val nearEnd = was.heardMs == null || was.durationMs <= 0 || was.heardMs > was.durationMs - ENDING_MS
            if (me.playId != song) {
                if (me.playId == target.playId || nearEnd) { movedOnAt = now; quiet(now, 1_500) } else return Act.TakeOver("picked another song")
            } else {
                if (wants == true && !me.wants && lead.wants && !nearEnd) return Act.TakeOver("paused")
                if (wants == false && me.wants && !lead.wants) return Act.TakeOver("played")
                val moved = if (me.heardMs != null && was.heardMs != null && was.playId == me.playId) me.heardMs - was.heardMs else 0
                val passed = if (was.playing) now - was.serverMs else 0
                if (abs(moved - passed) > JUMP_MS && !(moved < 0 && nearEnd)) return Act.TakeOver("moved to another place")
                if (queue.isNotEmpty() && me.queue != queue && me.queue.isNotEmpty()) return Act.TakeOver("changed Up Next")
            }
        }
        // Nothing plays there, and you start something here.
        if (calm && was != null && !heardIt && wants == false && me.wants && !lead.wants) return Act.TakeOver("played")
        if (calm) { song = me.playId; wants = me.wants; queue = me.queue }
        if (me.playing && me.playId == target.playId) heardIt = true

        if (me.playId != target.playId) {
            behindMs = null
            // Paused there: quiet here too, and its song is fetched when it plays (fetching one starts it).
            if (!lead.wants) {
                if (calm && me.wants && !me.buffering) { wants = false; quiet(now, 1_500); return Act.Pause }
                return Act.Nothing
            }
            // Over to the next song a moment before the lead: it's on its way (unless it's repeating the last one).
            if (movedOnAt > 0 && now - movedOnAt < ENDING_MS && !(at < 10_000 && now - movedOnAt > 3_000) && leadQueue.firstOrNull()?.playId == me.playId) return Act.Nothing
            if (now - loadedAt < 1_500) return Act.Nothing
            val left = if (me.heardMs != null && me.durationMs > 0) me.durationMs - me.heardMs else Long.MAX_VALUE
            val follows = me.queue.firstOrNull() == target.playId
            if (follows && me.playing && left < 1_200) return Act.Nothing // about to go there by itself
            val n = tries.merge(target.playId, 1, Int::plus) ?: 1
            if (n > 2 && now - loadedAt < 20_000L * n) return Act.Nothing // it won't play here: wait for the next one
            loadedAt = now; song = target.playId; wants = true; heardIt = false; movedOnAt = 0; queue = emptyList(); sought = false
            quiet(now, 1_500)
            if (follows && me.playing && at < 5_000) return Act.Next
            queueSet = leadQueue
            return Act.Load(target)
        }

        if (!calm) return Act.Nothing
        if (queueSet !== leadQueue && queueSet != leadQueue) {
            queueSet = leadQueue
            if (me.queue != leadQueue.map { it.playId }) { queue = emptyList(); quiet(now, 700); return Act.SetQueue(leadQueue) }
        }
        val end = me.durationMs
        if (end > 0 && at > end - 1_500) return Act.Nothing
        if (!lead.playing) {
            if (me.wants && !me.buffering) { wants = false; quiet(now, 800); return Act.Pause }
            // Waiting in the same place, so that both start from there.
            if (!me.wants && me.heardMs != null && abs(me.heardMs - at) > 400) { quiet(now, 1_000); return Act.Seek(at) }
            return Act.Nothing
        }
        if (!me.wants) { wants = true; quiet(now, 700); return Act.Play }
        if (!me.playing || me.buffering || me.heardMs == null) { steady.reset(); return Act.Nothing }
        tries.remove(target.playId)

        val gap = at + trimMs - me.heardMs
        if (abs(gap) > FAR_MS) return seek(at + trimMs, now)
        steady.add(gap)
        if (steady.count < 5) return Act.Nothing
        val behind = steady.middle!!
        behindMs = behind - trimMs
        if (sought) { sought = false; if (abs(behind) < 1_500) seekTakes = (seekTakes + behind).coerceIn(0, 3_000) }
        return if (abs(behind) > CLOSE_MS) Act.Align(behind) else Act.Nothing
    }

    /** An [Act.Align] was done and takes [ms]; or null: it couldn't be, so go there instead. */
    fun aligned(ms: Long?, lead: LeadNow, me: MeNow, trimMs: Long = 0): Act {
        if (ms != null) { quiet(me.serverMs, ms + 500); return Act.Nothing }
        return seek(lead.positionAt(me.serverMs) + trimMs, me.serverMs)
    }

    private fun seek(to: Long, now: Long): Act { sought = true; quiet(now, 1_800); return Act.Seek((to + seekTakes).coerceAtLeast(0)) }

    /** The trim changed, or something else that has to be measured anew. */
    fun remeasure() = steady.reset()

    companion object {
        /** Two devices in a room closer than this sound like one. */
        const val CLOSE_MS = 25L
        const val FAR_MS = 1_500L
        const val JUMP_MS = 1_500L
        /** This near a song's end, moving on is the song's doing (crossfades start up to 12 s before it). */
        const val ENDING_MS = 15_000L
    }
}
