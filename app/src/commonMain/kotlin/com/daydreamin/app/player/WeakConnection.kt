package com.daydreamin.app.player

import com.daydreamin.app.data.download.DownloadStatus
import com.daydreamin.app.data.download.Downloads
import com.daydreamin.app.data.devices.MyDevices
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.together.ListenTogether
import com.daydreamin.app.platform.Log
import com.daydreamin.app.ui.components.Toaster
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A connection too weak to play from: rather than sit in silence, the songs you have downloaded
 * take over, and the one that couldn't load comes after them.
 */
object WeakConnection {
    private const val PATIENCE_MS = 12_000L

    fun follow(scope: CoroutineScope) = scope.launch(Dispatchers.Main) {
        var stuckFor = 0L
        var lastPosition = -1L; var lastSong: String? = null
        while (true) {
            delay(1_000)
            val m = PlayerController.meta.value
            val song = m.currentSong
            val at = PlayerController.progress.value.positionMs
            val stuck = song != null && m.isBuffering && PlayerController.wantsToPlay && song.playId == lastSong && at == lastPosition && !Downloads.isDownloaded(song.playId)
            lastPosition = at; lastSong = song?.playId
            stuckFor = if (stuck) stuckFor + 1_000 else 0
            if (stuckFor < PATIENCE_MS || song == null) continue
            stuckFor = 0
            if (ListenTogether.room.value != null || MyDevices.state.value.let { it.linked && !it.leading }) continue
            val kept = Downloads.items.value.values.filter { it.status == DownloadStatus.DONE }.map { it.song }
            val plan = instead(song, m.queue, kept) ?: continue
            Log.w("WeakConnection", "'${song.title}' stuck for ${PATIENCE_MS / 1000}s: playing downloads")
            PlayerController.playSong(plan.first(), plan.drop(1), autoFillQueue = false)
            Toaster.show("Weak connection. Playing your downloads", durationMs = 3_500)
        }
    }

    /** What to play while [stuck] can't: what's downloaded in Up Next, or else any downloads, then the rest as it was. Null with nothing downloaded. */
    internal fun instead(stuck: Song, queue: List<Song>, downloaded: List<Song>): List<Song>? {
        val have = downloaded.associateBy { it.playId } - stuck.playId
        val fromQueue = queue.filter { it.playId in have }
        val first = fromQueue.ifEmpty { have.values.shuffled().take(25) }
        if (first.isEmpty()) return null
        return (first + stuck + queue).distinctBy { it.playId }
    }
}
