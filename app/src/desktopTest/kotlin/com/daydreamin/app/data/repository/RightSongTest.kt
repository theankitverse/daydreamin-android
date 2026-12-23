package com.daydreamin.app.data.repository

import com.daydreamin.app.data.Region
import com.daydreamin.app.data.taste.PlayStat
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test

/** What would really play for each song in a listening record (DAYDREAMIN_SONGS=taste.json), both as it is and with its own upload unknown. */
class RightSongTest {
    @Test fun theSongYouTapIsTheSongThatPlays() {
        val from = System.getenv("DAYDREAMIN_SONGS") ?: return println("[right-song] skipped (set DAYDREAMIN_SONGS)")
        Region.init("IN"); YouTubeExtractorService.init("IN")
        val repo = MusicRepository(); val gate = Semaphore(4)
        val songs = Json { ignoreUnknownKeys = true }.decodeFromString<List<PlayStat>>(File(from).readText()).map { it.song }.distinctBy { it.playId }
        val out = runBlocking(Dispatchers.IO) {
            songs.mapIndexed { i, s -> async { gate.withPermit {
                // Every third one as if its upload were blocked, so the search for a stand-in is tried too.
                val asked = if (i % 3 == 0) s.copy(id = "x$i", videoId = null) else s
                repo.resolveStream(asked).fold({ r ->
                    val t = r.track
                    val kind = when { r.videoId == s.videoId -> "OWN "; t != null && SearchRanking.sameSong(s.title, s.artist, t.title, t.artist) && (s.duration == 0 || kotlin.math.abs(t.durationSeconds - s.duration) <= maxOf(25, s.duration / 8)) -> "SAME"; else -> "LOOK" }
                    "$kind ${s.title.take(44)} ~ ${s.artist.take(24)} ${s.duration}s -> ${t?.title?.take(60)} ~ ${t?.artist?.take(20)} ${t?.durationSeconds}s"
                }, { "NONE ${s.title.take(44)} ~ ${s.artist.take(24)} ${s.duration}s: ${it.message?.take(80)}" })
            } } }.awaitAll()
        }
        System.getenv("DAYDREAMIN_SONGS_REPORT")?.let { File(it).writeText(out.joinToString("\n")) }
    }
}
