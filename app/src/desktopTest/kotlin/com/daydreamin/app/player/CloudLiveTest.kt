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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume
import java.io.File
import kotlin.test.Test

/**
 * A computer beside a phone, against a stand-in cloud on this machine (DAYDREAMIN_CLOUD=<its address>,
 * DAYDREAMIN_ACCOUNT=<email:password on it>). DAYDREAMIN_ROOM=<code> also listens along and prints how far apart they are.
 */
class CloudLiveTest {
    @Test fun besideAPhone() {
        val cloud = System.getenv("DAYDREAMIN_CLOUD"); Assume.assumeTrue(cloud != null)
        require("127.0.0.1" in cloud)
        CloudConfig.testServer = cloud
        val dir = File(System.getProperty("java.io.tmpdir"), "cloud-${System.nanoTime()}").apply { mkdirs() }
        TasteProfile.init(dir)
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir), 0)
        Region.init(null); YouTubeExtractorService.init(Region.country); YouTubeExtractorService.opusOnly = true
        runBlocking {
            val prefs = AppGraph.prefs
            val (email, password) = System.getenv("DAYDREAMIN_ACCOUNT").split(":")
            prefs.setUserName("Computer")
            suspend fun show(what: String) = println("$what: likes ${prefs.likedSongs.first().map { it.title }}, playlists ${prefs.playlists.first().map { it.name + "(" + it.songs.size + ")" }}, history ${prefs.history.first().size}")
            runCatching { Account.signUp(email, password) }.getOrElse { Account.signIn(email, password) }
            withTimeout(20_000) { Account.state.first { it.syncedAtMs > 0 } }
            show("after first sync")
            val code = System.getenv("DAYDREAMIN_ROOM")
            if (code == null) {
                val like = Song(id = "fromPc", title = "Liked on the computer", artist = "Test", videoId = "fromPcfromP")
                prefs.updateSynced { it.copy(likes = listOf(like) + it.likes) }
                delay(7_000); show("after liking"); println("problem: ${Account.state.value.problem}")
                return@runBlocking
            }
            PlayerController.ensureConnected()
            if (code == "host") {
                // The computer leads: plays, pauses, moves on; the phone is watched from outside.
                PlayerController.awaitReady()
                val q = Song(id = "fJ9rUzIMcZQ", title = "Bohemian Rhapsody", artist = "Queen", videoId = "fJ9rUzIMcZQ", duration = 354)
                val n = Song(id = "kJQP7kiw5Fk", title = "Despacito", artist = "Luis Fonsi", videoId = "kJQP7kiw5Fk", duration = 282)
                PlayerController.playSong(q, listOf(n), autoFillQueue = false)
                ListenTogether.start()
                File(System.getenv("DAYDREAMIN_CODE_FILE")).writeText(ListenTogether.room.value!!.code)
                withTimeout(60_000) { ListenTogether.room.first { (it?.people?.size ?: 0) > 1 } }
                repeat(40) {
                    delay(1_000)
                    val m = PlayerController.meta.value
                    println("${it}s at ${System.currentTimeMillis()} ${m.currentSong?.title} ${PlayerController.progress.value.positionMs} playing=${m.isPlaying} next=${m.queue.map { s -> s.title }}")
                    if (it == 14 || it == 19) PlayerController.togglePlayPause()
                    if (it == 28) PlayerController.next()
                }
                ListenTogether.leave(); PlayerController.disconnect(); return@runBlocking
            }
            ListenTogether.join(code)
            repeat(45) {
                delay(1_000)
                val m = PlayerController.meta.value; val r = ListenTogether.room.value
                val apart = ListenTogether.apartMs()
                println("${it}s ${m.currentSong?.title} playing=${m.isPlaying} loading=${m.isBuffering} apart=${apart}ms following=${r?.following} people=${r?.people} next=${m.queue.map { s -> s.title }}")
                if (it == 25) ListenTogether.suggest(Song(id = "fJ9rUzIMcZQ", title = "Bohemian Rhapsody", artist = "Queen", videoId = "fJ9rUzIMcZQ", duration = 354))
            }
            ListenTogether.leave(); PlayerController.disconnect()
        }
    }

    /**
     * This computer as one of your devices, beside a phone on the same account that's already playing
     * (DAYDREAMIN_DEVICES=1 and DAYDREAMIN_CLOUD, DAYDREAMIN_ACCOUNT as above): follows it, then takes the lead. First, Google sign-in there and back.
     */
    @Test fun oneOfYourDevices() {
        val cloud = System.getenv("DAYDREAMIN_CLOUD"); Assume.assumeTrue(cloud != null && System.getenv("DAYDREAMIN_DEVICES") == "1")
        require("127.0.0.1" in cloud)
        CloudConfig.testServer = cloud
        com.daydreamin.app.AppInfo.googleClient = "client"; com.daydreamin.app.AppInfo.googleSecret = "stand-in"
        val dir = File(System.getProperty("java.io.tmpdir"), "devices-${System.nanoTime()}").apply { mkdirs() }
        TasteProfile.init(dir)
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir), 0)
        Region.init(null); YouTubeExtractorService.init(Region.country); YouTubeExtractorService.opusOnly = true
        val mine = com.daydreamin.app.data.devices.MyDevices
        runBlocking {
            val browser = { url: String -> kotlin.concurrent.thread { java.net.URI(url).toURL().readText() }; Unit }
            suspend fun google() = com.daydreamin.app.platform.BrowserSignIn(browser).idToken()!!
            Account.signInWithGoogle(google())
            kotlin.test.assertEquals("googler@example.com" to true, Account.state.value.let { it.email to it.google })
            withTimeout(20_000) { Account.state.first { it.syncedAtMs > 0 } }
            Account.deleteWithGoogle(google()); kotlin.test.assertEquals(null, Account.state.value.email)
            println("google: in, synced, deleted")

            val (email, password) = System.getenv("DAYDREAMIN_ACCOUNT").split(":")
            Account.signIn(email, password)
            PlayerController.silent = true; PlayerController.ensureConnected()
            mine.onScreen.value = true; mine.start(dir)
            val phone = withTimeout(40_000) { mine.state.first { it.others.isNotEmpty() } }.others.first()
            mine.toggle(phone.id.takeIf { PlayerController.meta.value.currentSong != null } ?: mine.state.value.devices.first { it.me }.id)
            repeat(58) {
                delay(1_000)
                val m = PlayerController.meta.value
                if (it % 2 == 0) println("${it}s ${m.currentSong?.title} ${PlayerController.progress.value.positionMs} playing=${m.isPlaying} leading=${mine.leading} behind=${mine.behindMs}")
                when (it) {
                    14 -> { println("-- pause here"); PlayerController.togglePlayPause() }
                    18 -> { println("-- play here"); PlayerController.togglePlayPause() }
                    32 -> { println("-- drag here"); PlayerController.seekTo(100_000) }
                    44 -> { println("-- next here"); PlayerController.next() }
                }
            }
            println("-- closing"); mine.leave(); PlayerController.disconnect()
        }
    }

    /** The card with your devices, as drawn right now. */
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun picture(to: File) {
        com.daydreamin.app.ui.components.DevicesFlow.open = true
        val scene = androidx.compose.ui.ImageComposeScene(1000, 900, androidx.compose.ui.unit.Density(2f)) {
            com.daydreamin.app.ui.theme.DaydreaminTheme(accent = com.daydreamin.app.ui.theme.accentByName("Violet")) { com.daydreamin.app.ui.components.DevicesHost() }
        }
        try { repeat(20) { scene.render(it * 16_000_000L) }; to.writeBytes(scene.render(2_000_000_000L).encodeToData()!!.bytes) } finally { scene.close(); com.daydreamin.app.ui.components.DevicesFlow.open = false }
    }

    /**
     * Two computers on one account, each in its own process, sharing a folder (DAYDREAMIN_PAIR=<folder>, DAYDREAMIN_ROLE=beside or acting,
     * DAYDREAMIN_CLOUD as above). One only writes down what it plays; the other switches devices on and off and checks both.
     */
    @Test fun twoComputers() {
        val cloud = System.getenv("DAYDREAMIN_CLOUD"); val shared = System.getenv("DAYDREAMIN_PAIR"); Assume.assumeTrue(cloud != null && shared != null)
        require("127.0.0.1" in cloud)
        CloudConfig.testServer = cloud
        val acting = System.getenv("DAYDREAMIN_ROLE") == "acting"
        val dir = File(shared, if (acting) "acting" else "beside").apply { mkdirs() }; val notes = File(shared, "beside.txt"); val over = File(shared, "over")
        TasteProfile.init(dir)
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir), 0)
        Region.init(null); YouTubeExtractorService.init(Region.country); YouTubeExtractorService.opusOnly = true
        val mine = com.daydreamin.app.data.devices.MyDevices
        val queen = Song(id = "fJ9rUzIMcZQ", title = "Bohemian Rhapsody", artist = "Queen", videoId = "fJ9rUzIMcZQ", duration = 354)
        val fonsi = Song(id = "kJQP7kiw5Fk", title = "Despacito", artist = "Luis Fonsi", videoId = "kJQP7kiw5Fk", duration = 282)
        fun now() = PlayerController.meta.value.let { "${it.currentSong?.title}|${it.isPlaying}" }
        runBlocking {
            runCatching { Account.signUp("pair@example.com", "stand-in") }.getOrElse { Account.signIn("pair@example.com", "stand-in") }
            PlayerController.silent = true; PlayerController.ensureConnected(); mine.onScreen.value = true; mine.start(dir)
            if (!acting) {
                PlayerController.playSong(fonsi, listOf(queen), autoFillQueue = false)
                withTimeout(170_000) { while (!over.exists()) { notes.writeText(now()); delay(100) } }
                mine.leave(); PlayerController.disconnect(); return@runBlocking
            }
            suspend fun until(what: String, ms: Long = 20_000, ok: () -> Boolean) {
                val from = System.currentTimeMillis()
                while (!ok()) { if (System.currentTimeMillis() - from > ms) throw AssertionError("$what: here ${now()}, there ${notes.readText()}, ${mine.state.value}"); delay(50) }
                println("ok ${System.currentTimeMillis() - from} ms: $what")
            }
            try {
                until("they find each other", 40_000) { mine.state.value.others.isNotEmpty() }
                val me = mine.state.value.devices.first { it.me }.id; val other = mine.state.value.others.first().id
                PlayerController.playSong(queen, listOf(fonsi), autoFillQueue = false)
                until("playing here") { now() == "Bohemian Rhapsody|true" && PlayerController.heardAtMs() != null }
                PlayerController.togglePlayPause(); delay(500)
                mine.toggle(other)
                until("switched on while this one is paused, the other goes quiet") { notes.readText() == "Despacito|false" }
                val seen = HashSet<String>(); repeat(40) { seen += notes.readText(); delay(100) }
                kotlin.test.assertEquals(setOf("Despacito|false"), seen, "and stays quiet")
                PlayerController.togglePlayPause()
                until("play here plays there") { notes.readText() == "Bohemian Rhapsody|true" }
                delay(2_000); picture(File(shared, "devices.png"))
                repeat(8) { round ->
                    delay(1_500L + round * 37)
                    until("leading") { mine.leading }
                    mine.toggle(me)
                    until("round $round: switched off, it stops here", 4_000) { now().endsWith("|false") }
                    until("and that's the end of it", 4_000) { !mine.state.value.linked }
                    delay(600); kotlin.test.assertEquals("Bohemian Rhapsody|true", notes.readText(), "the other plays on")
                    PlayerController.togglePlayPause(); delay(300); mine.toggle(other)
                    until("together again") { mine.leading && mine.state.value.playingOn == 2 }
                }
            } finally { over.writeText("") ; mine.leave(); PlayerController.disconnect() }
        }
    }

    /** A download from before 1.9.1 holding the wrong song is found and swapped (DAYDREAMIN_SEARCH=1; takes about a minute). */
    @Test fun aWrongOldDownloadIsReplaced() {
        Assume.assumeTrue(System.getenv("DAYDREAMIN_SEARCH") == "1")
        val dir = File(System.getProperty("java.io.tmpdir"), "old-${System.nanoTime()}").apply { mkdirs() }
        val dl = File(dir, "downloads").apply { mkdirs() }
        // "Tum Hi Ho", saved from an upload of "Despacito"; and one that is what it says.
        val wrong = Song(id = "1440818839", title = "Tum Hi Ho", artist = "Arijit Singh", duration = 262, videoId = "kJQP7kiw5Fk")
        val right = Song(id = "1440650428", title = "Bohemian Rhapsody", artist = "Queen", duration = 354, videoId = "fJ9rUzIMcZQ")
        for (s in listOf(wrong, right)) File(dl, "${s.id}.webm").writeText("old")
        fun j(s: Song) = kotlinx.serialization.json.Json.encodeToString(Song.serializer(), s)
        File(dl, "index.json").writeText("[{\"song\":${j(wrong)},\"file\":\"${wrong.id}.webm\",\"bytes\":3},{\"song\":${j(right)},\"file\":\"${right.id}.webm\",\"bytes\":3}]")
        TasteProfile.init(dir)
        val prefs = AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir)
        AppGraph.init(dir, prefs, 0); Region.init(null); YouTubeExtractorService.init(Region.country); YouTubeExtractorService.opusOnly = true
        runBlocking {
            prefs.setSongDownloaded(right, true); prefs.setSongDownloaded(wrong, true)
            com.daydreamin.app.data.download.Downloads.init()
            val job = com.daydreamin.app.data.download.DownloadCheck.start(this)
            withTimeout(120_000) { job.join() }
            val now = com.daydreamin.app.data.download.Downloads.items.value
            println("wrong is now ${now[wrong.playId]}\nright is still ${now[right.playId]}")
            kotlin.test.assertNotEquals("kJQP7kiw5Fk", now[wrong.playId]!!.song.videoId)
            kotlin.test.assertTrue(File(dl, "${wrong.id}.webm").length() > 1_000_000)
            kotlin.test.assertEquals("old", File(dl, "${right.id}.webm").readText())
        }
    }
}
