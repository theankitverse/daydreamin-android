package com.daydreamin.app.player

import com.daydreamin.app.data.Region
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.repository.MusicRepository
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** Whole songs, not just their first minute: YouTube has handed out addresses that stop with a 403 after the first megabyte. `DAYDREAMIN_SEARCH=1`. */
class StreamHealthTest {
    @Test
    fun streamsKeepGoingPastTheFirstMegabyte() {
        if (System.getenv("DAYDREAMIN_SEARCH") != "1") { println("[streams] skipped (set DAYDREAMIN_SEARCH=1)"); return }
        Region.init("IN"); YouTubeExtractorService.init("IN"); YouTubeExtractorService.opusOnly = true
        val songs = listOf(
            "Nanchaku" to "Seedhe Maut", "Sohnea 2" to "Miel", "Sohnea" to "Miel", "Kangna Tera Ni" to "Dr Zeus", "High On You" to "Jind Universe", "Zaalima" to "Arijit Singh",
            "Starboy" to "The Weeknd", "Softly" to "Karan Aujla", "Tum Hi Ho" to "Arijit Singh", "Believer" to "Imagine Dragons", "295" to "Sidhu Moose Wala", "Perfect" to "Ed Sheeran",
        )
        val repo = MusicRepository(); val gate = Semaphore(4)
        val out = runBlocking(Dispatchers.IO) {
            songs.map { (t, a) -> async { gate.withPermit {
                val started = System.currentTimeMillis()
                runCatching {
                    val s = repo.resolveStream(Song(id = t, title = t, artist = a)).getOrThrow()
                    val ms = System.currentTimeMillis() - started
                    val client = Regex("[?&]c=([A-Z_0-9]+)").find(s.streamUrl)?.groupValues?.get(1)
                    val src = HttpByteSource(s.streamUrl); val buf = ByteArray(4096)
                    listOf(0L, 1_100_000L, 2_200_000L, src.size - 5_000).filter { it in 0 until src.size }.forEach { at -> src.open(at).use { check(it.read(buf) > 0) } }
                    "ok   $t  ${ms}ms client=$client ${s.codec} ${s.bitrateKbps}k ${src.size}"
                }.getOrElse { "FAIL $t  ${it.javaClass.simpleName}: ${it.message?.take(160)}" }
            } } }.awaitAll()
        }
        System.getenv("DAYDREAMIN_STREAM_REPORT")?.let { File(it).writeText(out.joinToString("\n")) }
        assertEquals(emptyList(), out.filter { it.startsWith("FAIL") })
    }
}
