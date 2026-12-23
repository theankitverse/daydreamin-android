package com.daydreamin.app.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.Region
import com.daydreamin.app.data.prefs.AppPreferences
import com.daydreamin.app.data.recommend.HomeFeedRepository
import com.daydreamin.app.data.recommend.Recommender
import com.daydreamin.app.data.recommend.VibeMaker
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.player.buildRadioQueue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Home, Up Next and Vibe made for real, from the listening in DAYDREAMIN_TASTE (a copy of an app's data folder). */
class MixQualityTest {
    @Test
    fun mixesAreVariedAndNeverRepeat() {
        val from = System.getenv("DAYDREAMIN_TASTE")?.let(::File) ?: return println("[mix] skipped (set DAYDREAMIN_TASTE)")
        val dir = Files.createTempDirectory("daydreamin-mix").toFile()
        listOf("taste.json", "daydreamin.preferences_pb").forEach { n -> File(from, n).takeIf { it.exists() }?.copyTo(File(dir, n)) }
        TasteProfile.init(dir)
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "daydreamin.preferences_pb") }, dir), 0)
        Region.init("IN"); YouTubeExtractorService.init("IN")
        val out = StringBuilder()
        runBlocking {
            val home = HomeFeedRepository()
            var t = System.currentTimeMillis()
            home.refresh()
            val feed = home.feed.value!!
            out.append("HOME ${System.currentTimeMillis() - t}ms based on ${feed.basedOn}, ${feed.seedIds.size} seeds\n")
            feed.topPicks.forEachIndexed { i, s -> out.append("%2d %-40s ~ %s\n".format(i + 1, s.title.take(40), s.artist.take(30))) }
            feed.shelves.forEach { sh -> out.append("-- ${sh.title} ${sh.subtitle.orEmpty()}: ${sh.songs.take(8).joinToString(" | ") { it.title.take(20) + "~" + it.artist.take(14) }}\n") }
            val all = feed.topPicks + feed.shelves.flatMap { it.songs }
            assertEquals(all.size, all.map { Recommender.titleKey(it.title) }.distinct().size, "a song appears twice on Home")

            val seed = TasteProfile.snapshot().values.filter { it.videoId != null }.maxBy { it.plays }
            t = System.currentTimeMillis()
            val next = buildRadioQueue(seed.song, seed.videoId!!)
            out.append("\nUP NEXT after ${seed.song.title} ~ ${seed.song.artist} ${System.currentTimeMillis() - t}ms\n")
            next.forEachIndexed { i, s -> out.append("%2d %-40s ~ %s\n".format(i + 1, s.title.take(40), s.artist.take(30))) }
            assertTrue(next.size >= 15, "up next has ${next.size}")

            listOf("rainy night drive", "gym punjabi", "90s bollywood romance").map { v ->
                async {
                    val at = System.currentTimeMillis(); val songs = VibeMaker.make(v)
                    "\nVIBE $v ${System.currentTimeMillis() - at}ms, ${songs.size} songs\n" + songs.take(24).joinToString(" | ") { it.title.take(26) + " ~ " + it.artist.take(18) } + "\n"
                }
            }.awaitAll().forEach { out.append(it) }
        }
        System.getenv("DAYDREAMIN_MIX_REPORT")?.let { File(it).writeText(out.toString()) }
        println(out)
        dir.deleteRecursively()
    }
}
