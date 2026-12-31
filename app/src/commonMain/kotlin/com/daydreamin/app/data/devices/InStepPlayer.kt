package com.daydreamin.app.data.devices

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.download.Downloads
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.platform.Log
import com.daydreamin.app.player.Followed
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.player.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** This device's player as the others see it. Asked on the main thread. */
internal object ThisPlayer {
    @Volatile private var ownFadeMs = 6_000L

    fun start(scope: CoroutineScope) { scope.launch { AppGraph.prefs.crossfadeSeconds.collect { ownFadeMs = it.coerceIn(0, 12) * 1_000L } } }

    /** Something worth telling the others at once, rather than at the next look. */
    fun changes() = PlayerController.meta.map { listOf(it.currentSong?.playId, it.isPlaying, it.isBuffering, it.repeatMode, it.queue.size) }.distinctUntilChanged()

    fun asLead(serverMs: Long): LeadNow {
        val m = PlayerController.meta.value; val heard = PlayerController.heardAtMs()
        return LeadNow(
            m.currentSong?.let(::asPlayed), heard ?: PlayerController.progress.value.positionMs, serverMs,
            playing = m.isPlaying && !m.isBuffering && heard != null, wants = PlayerController.wantsToPlay, fadeMs = ownFadeMs, loops = m.repeatMode == RepeatMode.ONE,
        )
    }

    fun asFollower(serverMs: Long): MeNow {
        val m = PlayerController.meta.value
        return MeNow(
            m.currentSong?.playId, PlayerController.heardAtMs(), PlayerController.progress.value.durationMs, m.isPlaying && !m.isBuffering, PlayerController.wantsToPlay, m.isBuffering,
            m.queue.map { it.playId }, serverMs, Followed.fadeMs.value ?: ownFadeMs, PlayerController.gaveUpOn,
        )
    }

    /** [song] with the recording it plays from here, so that the others play the same one rather than each finding their own. */
    fun asPlayed(song: Song): Song {
        val id = Downloads.downloadedSong(song.playId)?.videoId ?: YouTubeExtractorService.knownVideoId(song)
        return song.copy(videoId = id ?: song.videoId, reason = null)
    }
}

/** Does on this device's player what its [Follower] says, and gives the player its own settings back in the [end]. */
internal class Following(private val tag: String, private val clock: ServerClock, private val trimMs: () -> Long, private val lead: () -> LeadNow?, private val queue: () -> List<Song>) {
    private val pace = Pace()
    private var follower = Follower(pace)
    private var ownRepeat: RepeatMode? = null
    private var ticks = 0

    val behindMs: Long? get() = follower.behindMs

    /** As if it had just joined: what the player does now isn't you doing something. */
    fun restart() { follower = Follower(pace) }
    val settling: Boolean get() = follower.settling
    fun remeasure() = follower.remeasure()

    /** One look, on the main thread. What it did is done; what you did ([Act.TakeOver]) is for the caller. */
    fun step(): Act {
        val now = lead() ?: return Act.Nothing
        if (now.fadeMs != null) Followed.fadeMs.value = now.fadeMs
        repeatWith(now)
        val next = queue().filterNot { it.playId == now.song?.playId }
        val mine = ThisPlayer.asFollower(clock.now())
        var act = follower.step(now, next, mine, trimMs())
        if (act is Act.Align) {
            val by = act.byMs
            act = follower.aligned(PlayerController.alignBy(by), now, mine, trimMs())
            Log.d(tag, "${by}ms behind" + if (act is Act.Seek) ", too far to ease into" else "")
        }
        if (act != Act.Nothing) Log.d(tag, "${if (act is Act.Load) "load ${act.song.title}" else if (act is Act.SetQueue) "queue of ${act.songs.size}" else act} (at ${mine.heardMs}, lead at ${now.positionAt(mine.serverMs)})")
        fun entry() = follower.entry(now.song!!, trimMs, clock::now, lead)
        when (act) {
            Act.Nothing, is Act.Align, is Act.TakeOver -> Unit
            is Act.Load -> PlayerController.playSong(act.song, next, autoFillQueue = false, entry = entry())
            Act.Next -> PlayerController.moveOn(entry())
            is Act.SetQueue -> PlayerController.setQueue(act.songs)
            is Act.Play -> PlayerController.cue(entry())
            Act.Pause -> PlayerController.togglePlayPauseIfPlaying()
            is Act.Seek -> if (now.playing) PlayerController.cue(entry()) else PlayerController.seekTo(act.toMs)
        }
        if (++ticks % 40 == 0) follower.behindMs?.let { Log.d(tag, "in step, ${it}ms behind (clock within ${clock.withinMs}ms)") }
        return act
    }

    private fun repeatWith(lead: LeadNow) {
        val mine = PlayerController.meta.value.repeatMode
        if (lead.loops && mine != RepeatMode.ONE) { if (ownRepeat == null) ownRepeat = mine; PlayerController.setRepeat(RepeatMode.ONE) }
        // (Going round the whole list is the lead's to do as well: its Up Next has it all.)
        else if (!lead.loops && mine != RepeatMode.OFF) { if (ownRepeat == null) ownRepeat = mine; PlayerController.setRepeat(RepeatMode.OFF) }
    }

    fun end() { Followed.fadeMs.value = null; ownRepeat?.let(PlayerController::setRepeat); ownRepeat = null }
}
