package com.daydreamin.app.data.download

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.repository.SearchRanking
import com.daydreamin.app.data.youtube.YtTrack
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.platform.Log
import com.daydreamin.app.ui.components.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Before 1.9.1 a song without a video of its own (from the charts, an imported playlist) could be
 * downloaded from the wrong upload. This goes over the downloads once each, quietly, and swaps the
 * ones that aren't the song they say they are.
 */
object DownloadCheck {
    private const val TAG = "DownloadCheck"

    /** Whether [song]'s file could be the wrong one at all: its own upload is right by definition. */
    internal fun isWorthChecking(song: Song): Boolean = !song.videoId.isNullOrBlank() && song.id.isNotBlank() && song.videoId != song.id
    internal fun isWrong(song: Song, upload: YtTrack): Boolean = SearchRanking.standsInFor(song.title, song.artist, song.duration, upload) <= 0.0

    fun start(scope: CoroutineScope) = scope.launch(Dispatchers.IO) {
        delay(45_000) // nothing about opening the app waits on this
        val file = File(AppGraph.filesDir, "checked-downloads.json")
        val checked = runCatching { Json.decodeFromString<Set<String>>(file.readText()) }.getOrDefault(emptySet()).toMutableSet()
        fun done(song: Song) { checked += "${song.playId}=${song.videoId}"; runCatching { file.writeText(Json.encodeToString(checked.toSet())) } }
        var fixed = 0; var trouble = 0
        val list = Downloads.items.value.values.filter { it.status == DownloadStatus.DONE }.map { it.song }.filter { isWorthChecking(it) && "${it.playId}=${it.videoId}" !in checked }
        for (song in list) {
            if (trouble >= 3) break // offline, or YouTube wants a rest: the others next time
            try {
                val upload = YouTubeExtractorService.resolveVideoId(song.videoId!!).track ?: continue
                if (!isWrong(song, upload)) { done(song); continue }
                val right = YouTubeExtractorService.resolveForSong(song.artist, song.title, song.duration, not = song.videoId).takeIf { r -> r.track?.let { !isWrong(song, it) } == true }
                if (right != null && right.videoId != song.videoId) {
                    Log.i(TAG, "'${song.title}' was '${upload.title}': replacing it")
                    val swapped = song.copy(videoId = right.videoId)
                    Downloads.replace(swapped)
                    com.daydreamin.app.data.taste.TasteProfile.rememberVideoId(song, right.videoId)
                    done(swapped); fixed++
                } else done(song) // nothing better to be had: keep what's there
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // An upload that's gone can't be checked; the file still plays, so it stays.
                if (YouTubeExtractorService.isDead(song.videoId!!)) done(song) else trouble++
                Log.d(TAG, "couldn't check '${song.title}': ${e.message}")
            }
            delay(4_000)
        }
        if (fixed > 0) Toaster.show(if (fixed == 1) "Fixed a download that had the wrong song" else "Fixed $fixed downloads that had the wrong song", durationMs = 4_000)
    }
}
