package com.daydreamin.app.data.devices

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.player.Entry
import kotlin.math.abs

/** Where a player is against the server's clock (position minus time): steady while a song plays, whoever asks and whenever. The middle of the last few readings, as single ones jitter. */
class Steady(private val size: Int = 8) {
    private val last = ArrayDeque<Long>()
    fun add(offset: Long) { if (last.size == size) last.removeFirst(); last.addLast(offset) }
    fun reset() = last.clear()
    val count: Int get() = last.size
    val middle: Long? get() = if (last.isEmpty()) null else last.sorted()[last.size / 2]
}

/**
 * What the leading device plays. [positionMs] into [song] at [atMs] on the server's clock; [wants] but not [playing] is still loading.
 * [fadeMs] is how long its songs cross over (null: it didn't say), and [loops] that it plays the same song again and again.
 */
data class LeadNow(val song: Song?, val positionMs: Long, val atMs: Long, val playing: Boolean, val wants: Boolean, val fadeMs: Long? = null, val loops: Boolean = false) {
    fun positionAt(serverMs: Long) = if (playing) positionMs + (serverMs - atMs) else positionMs
}

/**
 * This device's player, at [serverMs]. [heardMs] is null while the song on screen isn't loaded. [fadeMs]: how long its songs cross over.
 * [gaveUpOn]: the last song it moved on from by itself because it wouldn't play.
 */
data class MeNow(
    val playId: String?, val heardMs: Long?, val durationMs: Long, val playing: Boolean, val wants: Boolean, val buffering: Boolean, val queue: List<String>, val serverMs: Long,
    val fadeMs: Long = 0, val gaveUpOn: String? = null,
)

/** Something you did on the device that follows. */
enum class YouDid(val words: String) { PAUSED("paused"), PLAYED("played"), PICKED("picked another song"), MOVED("moved to another place"), REQUEUED("changed Up Next") }

sealed interface Act {
    data object Nothing : Act
    /** You did something on this device: among your own devices it leads from here, and the others follow. */
    data class TakeOver(val why: YouDid) : Act
    data class Load(val song: Song) : Act
    /** The song that comes next here anyway: over to it without loading. */
    data object Next : Act
    data class SetQueue(val songs: List<Song>) : Act
    /** Starts from [atMs], which is where the lead will be by the time it's heard. */
    data class Play(val atMs: Long) : Act
    data object Pause : Act
    data class Seek(val toMs: Long) : Act
    data class Align(val byMs: Long) : Act
}

/** What the leading device tells the others, and when there's something to tell. */
class Leader(private val beatMs: Long) {
    private val steady = Steady()
    private var song: String? = null
    private var loadingSince = 0L
    private var lastLook: LeadNow? = null
    private var moving = false
    /** Since when it says it plays without having been seen to. */
    private var startingSince = 0L
    private var told: LeadNow? = null
    private var toldAt = 0L
    private var toldQueue: List<Song>? = null

    /** It only just started, or moved: worth looking more often until it's known exactly where it is. */
    val settling: Boolean get() = lastLook?.wants == true && steady.count < 6

    /**
     * [now] with its position read off more exactly than one look can. A player says it plays a moment
     * before there's sound, so it counts once its position is seen to move.
     */
    fun exact(now: LeadNow): LeadNow {
        val offset = now.positionMs - now.atMs
        if (!now.playing || song != now.song?.playId || abs((steady.middle ?: offset) - offset) > MOVED_MS) { steady.reset(); moving = false; lastLook = lastLook?.takeIf { it.playing && it.song?.playId == now.song?.playId } }
        song = now.song?.playId
        val before = lastLook
        if (before == null || !now.playing || !before.playing || now.atMs - before.atMs >= 40) lastLook = now
        if (!now.playing) { startingSince = 0; return now }
        if (!moving) {
            if (startingSince == 0L) startingSince = now.atMs
            moving = before != null && before.playing && now.atMs - before.atMs >= 40 && abs(offset - (before.positionMs - before.atMs)) < 25
            if (!moving) return now.copy(playing = false)
        }
        startingSince = 0
        steady.add(offset)
        return now.copy(positionMs = steady.middle!! + now.atMs)
    }

    fun queueIsNews(queue: List<Song>) = toldQueue != queue

    /** Is [now] (from [exact]) worth telling? [clock] is this device's, in ms. */
    fun isNews(now: LeadNow, queue: List<Song>, clock: Long): Boolean {
        val last = told ?: return true
        // (On to the next song without a break: told in a moment, with where it is. Told now, as not yet playing, it would stop everyone else's.)
        if (startingSince > 0 && last.playing && now.atMs - startingSince < 400) return false
        if (last.song != now.song || queueIsNews(queue) || last.fadeMs != now.fadeMs || last.loops != now.loops) return true
        // A moment's loading after a seek isn't told: the others would stop and start for nothing.
        if (now.wants && !now.playing) {
            if (loadingSince == 0L) loadingSince = clock
            if (last.wants && last.playing && clock - loadingSince < HICCUP_MS) return false
        } else loadingSince = 0
        val since = clock - toldAt
        val off = abs(now.positionAt(now.atMs) - last.positionAt(now.atMs))
        return last.playing != now.playing || last.wants != now.wants || off > MOVED_MS || since > beatMs
            // Read off more exactly since: worth telling, but not over and over.
            || (now.playing && steady.count >= 6 && (off > 20 && since > 2_000 || off > 50 && since > 400))
    }

    fun told(now: LeadNow, queue: List<Song>, clock: Long) { told = now; toldQueue = queue; toldAt = clock }

    private companion object {
        const val MOVED_MS = 400L
        const val HICCUP_MS = 700L
    }
}

/** How long a start takes to be heard on this device, beyond what its player accounts for. Learned as it goes, and kept from song to song. */
class Pace(var startTakes: Long = 0)

/**
 * Keeps one device in step with the one that leads, asked a few times a second what to do. It also
 * tells its own doing from yours: anything it didn't cause (a pause, a skip, another song, a drag of
 * the timeline) is you.
 */
class Follower(private val pace: Pace = Pace()) {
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
    private var waitedSince = 0L
    /** The last look that nothing done here has overtaken: the timeline moving since is you. */
    private var trusted: MeNow? = null
    private var measureFrom = 0L
    private var playingSince = 0L
    /** Just came in: how well that went is learned from. */
    private var sought = false

    /** Not known yet how close this is, or being put right: worth looking more often. */
    var settling = true
        private set

    /** How far behind the lead this device is; null until it's known. */
    var behindMs: Long? = null
        private set

    private fun quiet(now: Long, ms: Long) { quietUntil = maxOf(quietUntil, now + ms); measure(now + 100) }
    private fun measure(from: Long) { steady.reset(); lastGap = null; trusted = null; playingSince = 0; measureFrom = from }
    /** The last reading (when, and how far behind), to see that the position really moves. */
    private var lastGap: Pair<Long, Long>? = null

    /** [trimMs]: this device's own correction, set by ear. */
    fun step(lead: LeadNow, leadQueue: List<Song>, me: MeNow, trimMs: Long = 0): Act {
        val now = me.serverMs
        val was = before.also { before = me }
        val at = lead.positionAt(now)
        val target = lead.song ?: return Act.Nothing
        // Asleep, or stuck, for a while: what changed meanwhile isn't anything you just did.
        if (was == null || now - was.serverMs !in 0..2_500) { wants = null; song = null; quiet(now, 0) }
        val calm = now >= quietUntil
        if (!me.playing || me.buffering || me.heardMs == null) playingSince = 0 else if (playingSince == 0L) playingSince = now
        // (Where a player says it is, is rough for a moment after it starts.)
        val underWay = playingSince > 0 && now >= measureFrom && now - playingSince >= 250

        if (calm && was != null && heardIt && song != null) {
            val nearEnd = was.heardMs == null || was.durationMs <= 0 || was.heardMs > was.durationMs - ENDING_MS
            if (me.playId != song) {
                // Moved on by itself: with the lead, at the song's end, or from one that stopped playing here.
                if (me.playId == target.playId || nearEnd || me.gaveUpOn == song) { movedOnAt = now; quiet(now, 1_500) } else return Act.TakeOver(YouDid.PICKED)
            } else {
                if (wants == true && !me.wants && lead.wants && !nearEnd) return Act.TakeOver(YouDid.PAUSED)
                if (wants == false && me.wants && !lead.wants) return Act.TakeOver(YouDid.PLAYED)
                trusted?.let { t ->
                    if (me.heardMs != null && t.heardMs != null && t.playId == me.playId) {
                        val moved = me.heardMs - t.heardMs
                        if ((moved < -JUMP_MS && !nearEnd) || moved > now - t.serverMs + JUMP_MS) { trusted = me; return Act.TakeOver(YouDid.MOVED) }
                    }
                }
                if (queue.isNotEmpty() && me.queue != queue && me.queue.isNotEmpty()) return Act.TakeOver(YouDid.REQUEUED)
            }
        }
        // Nothing plays there, and you start something here.
        if (calm && was != null && !heardIt && wants == false && me.wants && !lead.wants) return Act.TakeOver(YouDid.PLAYED)
        if (calm) { song = me.playId; wants = me.wants; queue = me.queue; if (trusted != null || underWay || !me.wants && !me.buffering) trusted = me }
        settling = lead.wants
        if (me.playing && me.playId == target.playId) heardIt = true

        if (me.playId != target.playId) {
            behindMs = null
            // Paused there: quiet here too, and its song is fetched when it plays (fetching one starts it).
            if (!lead.wants) {
                if (calm && me.wants && !me.buffering) { wants = false; quiet(now, 1_500); return Act.Pause }
                return Act.Nothing
            }
            // Over to the next song a moment before the lead: it's on its way (unless it's repeating the last one).
            val length = target.duration * 1000L
            if (leadQueue.firstOrNull()?.playId == me.playId) {
                if (movedOnAt > 0 && now - movedOnAt < ENDING_MS && !(at < 10_000 && now - movedOnAt > 3_000)) return Act.Nothing
                if (length > 0 && at in length - ENDING_MS..length + 3_000) return Act.Nothing
            }
            if (now - loadedAt < 1_500) return Act.Nothing
            val left = if (me.heardMs != null && me.durationMs > 0) me.durationMs - me.heardMs else Long.MAX_VALUE
            val follows = me.queue.firstOrNull() == target.playId
            // About to go there by itself, or already crossing over to it.
            if (follows && me.playing && left < me.fadeMs + 1_200) return Act.Nothing
            // Skipped to there, and there's no sound yet: this one plays on until there is, then over to it at once.
            if (follows && me.playing && !lead.playing && at < 5_000) return Act.Nothing
            // Nearly over there: the next one is worth fetching, this one isn't.
            if (lead.playing && length > 30_000 && at > length - 4_000 && at < length + 5_000) return Act.Nothing
            // It doesn't say yet which recording it found: a moment's wait, rather than finding another one here.
            if (target.videoId == null && !lead.playing) {
                if (waitedSince == 0L || now - waitedSince > 20_000) waitedSince = now
                if (now - waitedSince < 4_000) return Act.Nothing
            }
            val n = tries.merge(target.playId, 1, Int::plus) ?: 1
            if (n > 2 && now - loadedAt < 20_000L * n) return Act.Nothing // it won't play here: wait for the next one
            loadedAt = now; song = target.playId; wants = true; heardIt = false; movedOnAt = 0; queue = emptyList(); sought = false; waitedSince = 0
            quiet(now, 900)
            if (follows && me.playing && at < 5_000) return Act.Next
            queueSet = leadQueue
            return Act.Load(target)
        }

        if (!calm && !(lead.playing && me.wants)) return Act.Nothing
        if (calm && queueSet !== leadQueue && queueSet != leadQueue) {
            // (A song it has found since is the same song, but has to be played from the same recording.)
            val found = leadQueue.take(3).any { q -> q.videoId != null && queueSet?.firstOrNull { it.playId == q.playId }?.let { it.videoId != q.videoId } == true }
            queueSet = leadQueue
            if (found || me.queue != leadQueue.map { it.playId }) { queue = emptyList(); quiet(now, 700); return Act.SetQueue(leadQueue) }
        }
        val end = me.durationMs
        if (end > 0 && at > end - 1_500) return Act.Nothing
        if (!lead.playing) {
            if (me.wants && !me.buffering) { wants = false; quiet(now, 800); return Act.Pause }
            // Waiting in the same place, so that both start from there.
            if (!me.wants && me.heardMs != null && abs(me.heardMs - at) > 400) { quiet(now, 1_000); return Act.Seek(at) }
            return Act.Nothing
        }
        if (!me.wants) { wants = true; sought = true; quiet(now, 900); return Act.Play((at + trimMs).coerceAtLeast(0)) }
        if (!me.playing || me.buffering || me.heardMs == null) { steady.reset(); return Act.Nothing }
        tries.remove(target.playId)

        if (!underWay) return Act.Nothing
        val gap = at + trimMs - me.heardMs
        if (abs(gap) > FAR_MS) return if (calm) seek(at + trimMs, now) else Act.Nothing
        // A player can say it plays half a second before there's sound: its position stands still, which isn't falling behind.
        val last = lastGap
        if (last == null) { lastGap = now to gap; return Act.Nothing }
        if (now - last.first < 30) return Act.Nothing
        lastGap = now to gap
        if (abs(gap - last.second) > 25) { steady.reset(); return Act.Nothing }
        steady.add(gap)
        if (steady.count < 5) return Act.Nothing
        val behind = steady.middle!!
        behindMs = behind - trimMs
        // (By half, as the lead's own reading of where it was may have been off too.)
        if (sought) { sought = false; if (abs(behind) < 1_000) pace.startTakes = (pace.startTakes + behind / 2).coerceIn(-150, 600) }
        settling = abs(behind) > CLOSE_MS
        return if (settling) Act.Align(behind) else Act.Nothing
    }

    /** An [Act.Align] was done and takes [ms]; or null: it couldn't be, so go there instead. */
    fun aligned(ms: Long?, lead: LeadNow, me: MeNow, trimMs: Long = 0): Act {
        if (ms != null) { quiet(me.serverMs, ms + 300); measure(me.serverMs + ms + 50); return Act.Nothing }
        return seek(lead.positionAt(me.serverMs) + trimMs, me.serverMs)
    }

    /**
     * How [song] comes in here, from an [Act.Load], [Act.Play], [Act.Seek] or [Act.Next]: right with the
     * lead, and waiting for it if it isn't playing yet. [lead] and [serverMs] are asked at that moment.
     */
    fun entry(song: Song, trimMs: () -> Long, serverMs: () -> Long, lead: () -> LeadNow?): Entry {
        fun there() = lead()?.takeIf { it.song?.playId == song.playId }
        return Entry(
            atMs = { readyIn -> there()?.let { if (it.playing) it.positionAt(serverMs()) + trimMs() + pace.startTakes + readyIn else it.positionMs }?.coerceAtLeast(0) ?: 0 },
            // (Over to another song meanwhile: that one's on its way here too.)
            plays = { (lead()?.let { it.song?.playId != song.playId || it.playing } != false).also { if (!it) wants = false } },
            startsIn = { at -> there()?.takeIf { it.playing }?.let { sought = true; at - it.positionAt(serverMs()) - trimMs() - pace.startTakes } ?: 0 },
        )
    }

    private fun seek(to: Long, now: Long): Act { sought = true; quiet(now, 1_000); return Act.Seek(to.coerceAtLeast(0)) }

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
