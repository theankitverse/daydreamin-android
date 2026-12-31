package com.daydreamin.app.player

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.Region
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.cloud.CloudConfig
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.AppPreferences
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.together.ListenTogether
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume
import java.io.File
import kotlin.test.Test

/**
 * Two people in a room, each in its own process on this machine, against a stand-in cloud (DAYDREAMIN_CLOUD=<its address>), sharing a
 * folder (DAYDREAMIN_PAIR=<folder>, DAYDREAMIN_ROLE=host or guest). Each writes down, 50 times a second, what it plays and where it is
 * (<role>.csv), and what was done when (<role>.did), so that how far apart they really were can be read off afterwards.
 */
class RoomLiveTest {
    @Test fun aRoom() {
        val cloud = System.getenv("DAYDREAMIN_CLOUD"); val shared = System.getenv("DAYDREAMIN_PAIR"); val role = System.getenv("DAYDREAMIN_ROLE")
        // The two halves can be run at once, each with a folder and a cloud of its own: what the host does, and what the guest does.
        val part = System.getenv("DAYDREAMIN_PART") ?: "both"; val drops = part == "drop"; val hostActs = part != "guest" && !drops; val guestActs = part != "host" && !drops
        Assume.assumeTrue(cloud != null && shared != null && role in listOf("host", "guest"))
        require("127.0.0.1" in cloud)
        CloudConfig.testServer = cloud
        val dir = File(shared, role).apply { mkdirs() }; val codeFile = File(shared, "code"); val turn = File(shared, "turn"); val over = File(shared, "over")
        TasteProfile.init(dir)
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir), 0)
        Region.init(null); YouTubeExtractorService.init(Region.country); YouTubeExtractorService.opusOnly = true
        val queen = Song(id = "fJ9rUzIMcZQ", title = "Bohemian Rhapsody", artist = "Queen", videoId = "fJ9rUzIMcZQ", duration = 354)
        val fonsi = Song(id = "kJQP7kiw5Fk", title = "Despacito", artist = "Luis Fonsi", videoId = "kJQP7kiw5Fk", duration = 282)
        val sheeran = Song(id = "JGwWNGJdvx8", title = "Shape of You", artist = "Ed Sheeran", videoId = "JGwWNGJdvx8", duration = 264)
        val rick = Song(id = "dQw4w9WgXcQ", title = "Never Gonna Give You Up", artist = "Rick Astley", videoId = "dQw4w9WgXcQ", duration = 213)
        val did = File(shared, "$role.did").apply { writeText("") }
        fun did(what: String) = did.appendText("${System.currentTimeMillis()},$what\n")
        runBlocking {
            AppGraph.prefs.setUserName(role)
            val email = "$role@example.com"
            runCatching { Account.signUp(email, "stand-in") }.getOrElse { Account.signIn(email, "stand-in") }
            PlayerController.silent = true; PlayerController.ensureConnected()
            val log = File(shared, "$role.csv").bufferedWriter()
            val logging = launch(Dispatchers.Default) {
                while (true) { delay(20); val m = PlayerController.meta.value; log.write("${System.currentTimeMillis()},${m.currentSong?.id},${PlayerController.heardAtMs()},${m.isPlaying && !m.isBuffering}\n") }
            }
            suspend fun step(what: String, seconds: Int, act: () -> Unit) { did(what); act(); delay(seconds * 1_000L) }
            try {
                if (role == "host") {
                    PlayerController.playSong(queen, listOf(fonsi, sheeran), autoFillQueue = false)
                    withTimeout(30_000) { PlayerController.meta.first { it.isPlaying && !it.isBuffering } }
                    PlayerController.seekTo(60_000)
                    ListenTogether.start(); codeFile.writeText(ListenTogether.room.value!!.code)
                    withTimeout(60_000) { ListenTogether.room.first { (it?.people?.size ?: 0) > 1 } }
                    step("joined", 9) {}
                    if (hostActs) {
                    step("pause", 2) { PlayerController.togglePlayPause() }
                    step("play", 6) { PlayerController.togglePlayPause() }
                    step("drag", 7) { PlayerController.seekTo(200_000) }
                    step("skip", 7) { PlayerController.next() }
                    step("pick", 8) { PlayerController.playSong(rick, listOf(sheeran, queen), autoFillQueue = false) }
                    step("near the end", 16) { PlayerController.seekTo(199_000) }
                    }
                    // Every open connection goes silent without closing, as when a phone changes networks: the room finds out by itself.
                    if (drops) { step("cut off", 1) { java.net.URL("$cloud/drop").readText() }; step("skip while cut off", 32) { PlayerController.next() } }
                    did("guest's turn"); turn.writeText("")
                    withTimeout(60_000) { while (!over.exists()) delay(100) }
                } else {
                    withTimeout(60_000) { while (!codeFile.exists() || codeFile.length() < 6) delay(50) }
                    ListenTogether.join(codeFile.readText())
                    withTimeout(120_000) { while (!turn.exists()) delay(100) }
                    if (guestActs) {
                    step("guest pauses", 3) { PlayerController.togglePlayPause() }
                    step("guest plays", 5) { PlayerController.togglePlayPause() }
                    step("guest picks", 9) { PlayerController.playSong(fonsi, listOf(queen), autoFillQueue = false) }
                    step("guest drags", 7) { PlayerController.seekTo(120_000) }
                    }
                    over.writeText("")
                }
            } finally { logging.cancel(); synchronized(log) { log.flush() }; ListenTogether.leave(); PlayerController.disconnect() }
        }
    }
}
