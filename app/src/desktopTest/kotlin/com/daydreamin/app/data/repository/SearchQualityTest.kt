package com.daydreamin.app.data.repository

import com.daydreamin.app.data.Region
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Real searches against the live catalogs: does the song people mean come first? Needs a network
 * connection; run with `DAYDREAMIN_SEARCH=1 ./gradlew :app:desktopTest --tests '*SearchQualityTest*'`.
 */
class SearchQualityTest {
    /** [want]: words that must be in the right result's title; [by]: any one of these in its artist (empty: any artist). */
    private class Case(val query: String, val want: String, vararg val by: String)

    private val cases = listOf(
        // exact and partial titles
        Case("tum hi ho", "tum hi ho", "arijit", "mithoon"), Case("kesariya", "kesariya", "arijit", "pritam"),
        Case("shape of you", "shape of you", "sheeran"), Case("blinding lights", "blinding lights", "weeknd"),
        Case("believer", "believer", "imagine"), Case("perfect", "perfect", "sheeran"), Case("hello", "hello", "adele"),
        Case("faded", "faded", "walker"), Case("starboy", "starboy", "weeknd"), Case("excuses", "excuses", "dhillon"),
        Case("brown munde", "brown munde", "dhillon", "gurinder"), Case("295", "295", "moose"), Case("levels", "levels", "moose", "avicii"),
        Case("channa mereya", "channa mereya", "arijit", "pritam"), Case("apna bana le", "apna bana le", "arijit", "sachin"),
        Case("raataan lambiyan", "raataan lambiyan", "jubin", "tanishk"), Case("softly", "softly", "aujla"),
        Case("namo namo", "namo namo", "amit trivedi"), Case("zaalima", "zaalima", "arijit", "pritam", "harshdeep"),
        // names YouTube wants to respell, or that many songs share
        Case("nanchaku", "nanchaku", "seedhe"), Case("namastute", "namastute", "seedhe"), Case("swah", "swah", "seedhe"), Case("khatta flow", "khatta flow", "seedhe"), Case("baller", "baller", "shubh"),
        Case("cheques", "cheques", "shubh"), Case("no love", "no love", "shubh"), Case("jhol", "jhol", "maanu"), Case("husn", "husn", "anuv"), Case("inaam", "inaam", "anuv"), Case("tauba tauba", "tauba tauba", "aujla"),
        Case("millionaire", "millionaire", "honey"), Case("52 bars", "52 bars", "aujla"), Case("sahiba", "sahiba", "rikhari", "jasleen"), Case("summer high", "summer high", "dhillon"), Case("tu hai kahan", "tu hai kahan", "aur"),
        Case("pasoori", "pasoori", "sethi", "shae"), Case("maan meri jaan", "maan meri jaan", "king"), Case("basti ka hasti", "basti ka hasti", "stan"), Case("mirchi", "mirchi", "divine"),
        // typing and spelling
        Case("shape of yuo", "shape of you", "sheeran"), Case("blindng lights", "blinding lights", "weeknd"), Case("kesarya", "kesariya", "arijit", "pritam"),
        Case("chana mereya", "channa mereya", "arijit", "pritam"), Case("ratan lambiya", "raataan lambiyan", "jubin", "tanishk"), Case("beliver", "believer", "imagine"),
        // half typed
        Case("blinding li", "blinding lights", "weeknd"), Case("tum hi h", "tum hi ho", "arijit", "mithoon"), Case("bohemian rh", "bohemian rhapsody", "queen"),
        // with extra words
        Case("arijit singh tum hi ho", "tum hi ho", "arijit", "mithoon"), Case("perfect ed sheeran", "perfect", "sheeran"), Case("ed sheeran perfect song", "perfect", "sheeran"),
        Case("tum hi ho aashiqui 2", "tum hi ho", "arijit", "mithoon"), Case("kesariya brahmastra full song", "kesariya", "arijit", "pritam"),
        Case("hello by adele", "hello", "adele"), Case("honey singh blue eyes", "blue eyes", "honey"), Case("sidhu moose wala so high", "so high", "moose"),
        // Hindi and other scripts
        Case("तुम ही हो", "tum hi ho", "arijit", "mithoon"), Case("केसरिया", "kesariya", "arijit", "pritam"),
        // lyrics
        Case("is this the real life is this just fantasy", "bohemian rhapsody", "queen"), Case("i found a love for me darling just dive right in", "perfect", "sheeran"),
        Case("hum tere bin ab reh nahi sakte", "tum hi ho", "arijit", "mithoon"),
        // asking for a version
        Case("tum hi ho lofi", "lofi"), Case("kesariya lofi", "lofi"),
        // artists: any of their songs
        Case("arijit singh", "", "arijit"), Case("karan aujla", "", "aujla"), Case("the weeknd", "", "weeknd"), Case("ap dhillon", "", "dhillon"), Case("krsna", "", "krsna", "kr\$na"),
        Case("seedhe maut", "", "seedhe"), Case("taylor swift", "", "taylor"),
    )

    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    @Test
    fun theSongYouMeanComesFirst() {
        if (System.getenv("DAYDREAMIN_SEARCH") != "1") { println("[search] skipped (set DAYDREAMIN_SEARCH=1)"); return }
        Region.init("IN")
        YouTubeExtractorService.init(Region.country)
        val repo = MusicRepository()
        val gate = Semaphore(2)
        val lines = runBlocking {
            cases.map { c ->
                async {
                    gate.withPermit {
                        val t = System.currentTimeMillis()
                        val found = repo.smartSearch(c.query).getOrDefault(emptyList())
                        val ms = System.currentTimeMillis() - t
                        val at = found.indexOfFirst { s ->
                            (c.want.isEmpty() || norm(c.want) in norm(s.title)) && (c.by.isEmpty() || c.by.any { norm(it) in norm(s.artist) || norm(it).replace(" ", "") in norm(s.artist).replace(" ", "") })
                        } + 1
                        Triple(at, ms, "%-3s %5dms  %-48s %s".format(if (at == 0) "--" else "#$at", ms, c.query, found.take(3).joinToString(" | ") { "${it.title.take(34)} ~ ${it.artist.take(22)}" }))
                    }
                }
            }.awaitAll()
        }
        val first = lines.count { it.first == 1 }
        val top3 = lines.count { it.first in 1..3 }
        val report = lines.joinToString("\n") { it.third } + "\nYouTube Music answering: ${runBlocking { runCatching { YouTubeExtractorService.searchSongs("faded") }.isSuccess }}\nfirst: $first/${lines.size}  top 3: $top3/${lines.size}  missing: ${lines.count { it.first == 0 }}  median: ${lines.map { it.second }.sorted()[lines.size / 2]}ms"
        System.getenv("DAYDREAMIN_SEARCH_REPORT")?.let { File(it).writeText(report) }
        println(report)
        assertTrue(first >= lines.size * 0.85, "first for $first of ${lines.size}")
    }
}
