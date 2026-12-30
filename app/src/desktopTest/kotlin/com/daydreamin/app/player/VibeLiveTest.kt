package com.daydreamin.app.player

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.Region
import com.daydreamin.app.data.download.Downloads
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.AppPreferences
import com.daydreamin.app.data.recommend.Recommender
import com.daydreamin.app.data.recommend.VibeMaker
import com.daydreamin.app.data.recommend.VibeMood
import com.daydreamin.app.data.recommend.Vibes
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Vibes with the real player and the real YouTube: played, steered while they play, and carried on
 * when they run out. `DAYDREAMIN_TASTE=<a copy of an app's data folder>` turns it on; it needs a
 * sound device and plays silently.
 */
class VibeLiveTest {
    private val meta get() = PlayerController.meta.value
    private val out = StringBuilder()
    private fun log(s: String) { println("[vibe] $s"); out.append(s).append('\n') }
    private fun show(songs: List<Song>, n: Int = 14) = songs.take(n).joinToString(" | ") { it.title.take(24) + " ~ " + it.artist.take(16) }
    private fun keys(songs: List<Song>) = songs.mapTo(HashSet()) { Recommender.titleKey(it.title) }
    private fun waitFor(what: String, timeoutMs: Long = 30_000, cond: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!cond()) { if (System.currentTimeMillis() - start > timeoutMs) error("timed out waiting for: $what"); Thread.sleep(50) }
    }
    private fun <T> timed(what: String, block: suspend () -> T): T {
        val at = System.currentTimeMillis()
        return runBlocking { block() }.also { log("   ($what took ${System.currentTimeMillis() - at}ms)") }
    }

    @Test
    fun vibesAndThePlayer() {
        val from = System.getenv("DAYDREAMIN_TASTE")?.let(::File) ?: return println("[vibe] skipped (set DAYDREAMIN_TASTE)")
        val dir = Files.createTempDirectory("daydreamin-vibe").toFile()
        listOf("taste.json", "daydreamin.preferences_pb", "home_feed.json").forEach { n -> File(from, n).takeIf { it.exists() }?.copyTo(File(dir, n)) }
        TasteProfile.init(dir)
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "daydreamin.preferences_pb") }, dir), 0)
        Region.init("IN"); YouTubeExtractorService.init("IN"); YouTubeExtractorService.opusOnly = true
        Downloads.init()
        AppGraph.startHomeFeed()
        waitFor("Home") { AppGraph.homeFeedOrNull != null }
        PlayerController.silent = true; PlayerController.ensureConnected()
        val volume = PlayerController.volume.value
        PlayerController.setVolume(0f)
        try { scenario(dir) } finally {
            PlayerController.setVolume(volume)
            System.getenv("DAYDREAMIN_VIBE_REPORT")?.let { File(it).writeText(out.toString()) }
            dir.deleteRecursively()
        }
    }

    private fun scenario(dir: File) {
        log("an idea of your own: ${runBlocking { VibeMaker.ideaForYou() }}")
        var vibe = timed("making") { Vibes.make("rainy night drive") }
        log("1. ${vibe.title}: ${vibe.songs.size} songs\n   ${show(vibe.songs)}")
        assertTrue(vibe.songs.size >= 20)

        Vibes.play(vibe)
        waitFor("it to play") { meta.isPlaying && !meta.isBuffering && PlayerController.progress.value.positionMs > 500 }
        assertEquals(vibe.id, Vibes.state.value.playingId)

        val on = meta.currentSong!!.playId
        val upNext = meta.queue
        vibe = timed("livelier") { Vibes.remake(vibe, mood = VibeMood.LIVELIER) }
        waitFor("Up Next to change") { meta.queue.isNotEmpty() && meta.queue != upNext }
        log("2. livelier: Up Next has ${meta.queue.size}, ${(keys(meta.queue) - keys(upNext)).size} of them new\n   ${show(meta.queue)}")
        assertEquals(on, meta.currentSong?.playId, "the song that's on carries on")
        assertTrue(meta.isPlaying && !meta.isBuffering)
        val lively = keys(vibe.songs)
        vibe = timed("calmer") { Vibes.remake(vibe, mood = VibeMood.CALMER) }
        log("3. calmer\n   ${show(vibe.songs)}")
        val both = keys(vibe.songs) intersect lively
        log("   ${both.size} of ${vibe.songs.size} are in the livelier one too")
        assertTrue(both.size <= vibe.songs.size / 3, "calmer and livelier are different music")
        val shown = keys(vibe.songs)
        vibe = timed("different") { Vibes.remake(vibe, different = true) }
        val again = keys(vibe.songs.drop(1)) intersect shown
        log("4. different: ${vibe.songs.size} songs, ${again.size} seen before\n   ${show(vibe.songs)}")
        assertTrue(again.size <= 2, "$again")

        val out = vibe.songs[5]
        Vibes.remove(vibe, out)
        waitFor("it to leave Up Next") { meta.queue.none { it.playId == out.playId } }
        vibe = Vibes.find(vibe.id)!!
        assertTrue(Recommender.titleKey(out.title) !in keys(runBlocking { Vibes.remake(vibe) }.songs), "what you took out stays out")

        // To its end: more of the same vibe follows, nothing twice.
        vibe = Vibes.find(vibe.id)!!
        val offered = vibe.offered.toSet()
        PlayerController.playFromList(vibe.songs, vibe.songs.size - 2)
        waitFor("the last but one") { meta.currentSong?.playId == vibe.songs[vibe.songs.size - 2].playId && meta.isPlaying && !meta.isBuffering }
        Thread.sleep(2_000)
        PlayerController.next()
        waitFor("the last") { meta.currentSong?.playId == vibe.songs.last().playId }
        waitFor("more of it", 40_000) { meta.queue.size >= 5 && Vibes.find(vibe.id)!!.has(meta.queue.first()) }
        log("5. carries on with ${meta.queue.size}\n   ${show(meta.queue)}")
        assertEquals(emptySet(), keys(meta.queue) intersect offered)
        assertEquals(vibe.id, Vibes.state.value.playingId)

        val seed = runBlocking { TasteProfile.snapshot() }.values.filter { it.videoId != null }.maxBy { it.plays }.song
        val like = timed("like a song") { Vibes.make("", "Like ${seed.title}", from = seed) }
        log("6. like ${seed.title} ~ ${seed.artist}: ${like.songs.size}\n   ${show(like.songs)}")
        assertEquals(seed.playId, like.songs.first().playId)
        assertTrue(like.songs.size >= 15)
        val slow = timed("calmer") { Vibes.remake(like, mood = VibeMood.CALMER) }
        val quick = timed("livelier") { Vibes.remake(like, mood = VibeMood.LIVELIER) }
        log("   calmer: ${show(slow.songs)}\n   livelier: ${show(quick.songs)}\n   in both: ${(keys(slow.songs) intersect keys(quick.songs)).size}")
        assertTrue((keys(slow.songs) intersect keys(quick.songs)).size <= slow.songs.size / 2, "a song's vibe can be steered too")
        val other = timed("different") { Vibes.remake(like, different = true) }
        log("   different: ${other.songs.size}\n   ${show(other.songs)}")

        PlayerController.playSong(Song(id = "kNCqgNnd2co", title = "Nanchaku", artist = "Seedhe Maut", duration = 194, videoId = "kNCqgNnd2co"))
        waitFor("the vibe to end") { Vibes.state.value.playingId == null }
        assertNotEquals(0, Vibes.state.value.recent.size)
        waitFor("it to be saved", 5_000) { File(dir, "vibes.json").let { it.exists() && it.readText().contains("rainy night drive") } }
        log("7. another song ends it; ${Vibes.state.value.recent.size} vibes kept")
    }
}
