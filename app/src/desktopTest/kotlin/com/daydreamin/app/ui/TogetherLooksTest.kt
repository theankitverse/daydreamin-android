package com.daydreamin.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.background
import com.daydreamin.app.data.together.ListenTogether
import com.daydreamin.app.player.PlaybackMeta
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.ui.components.MiniPlayer
import com.daydreamin.app.ui.screens.nowplaying.NowPlayingScreen
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment
import com.daydreamin.app.ui.components.RoomPill
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import com.daydreamin.app.ui.screens.home.HomeScreen
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.daydreamin.app.ui.components.TogetherButton
import com.daydreamin.app.ui.components.TogetherCard
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.AppPreferences
import com.daydreamin.app.data.together.Away
import com.daydreamin.app.data.together.Person
import com.daydreamin.app.data.together.Room
import com.daydreamin.app.ui.components.InRoom
import com.daydreamin.app.ui.components.Lobby
import com.daydreamin.app.ui.components.TogetherSheet
import com.daydreamin.app.ui.components.codeIn
import com.daydreamin.app.ui.components.withWhom
import com.daydreamin.app.ui.theme.DaydreaminTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class TogetherLooksTest {
    private val song = Song(id = "JGwWNGJdvx8", title = "Shape of You", artist = "Ed Sheeran", cover = "https://i.ytimg.com/vi/JGwWNGJdvx8/hqdefault.jpg", coverXl = "https://i.ytimg.com/vi/JGwWNGJdvx8/hqdefault.jpg", videoId = "JGwWNGJdvx8")
    private val ankit = Person("a", "Ankit", host = true, me = true); private val rahul = Person("rahul", "Rahul", host = false, me = false)
    private val priya = Person("p7", "Priya", host = false, me = false, away = true); private val sam = Person("sam-11", "Sam", host = false, me = false)
    private val hosting = Room("K7M2QX", hosting = true, people = listOf(ankit, rahul, sam, priya), hostName = "Ankit", song = song, playing = true, inStep = true)
    private val guest = Room("K7M2QX", hosting = false, people = listOf(ankit.copy(me = false), rahul.copy(me = true), sam), hostName = "Ankit", song = song, playing = true, inStep = true)

    @Test fun whoYouAreWith() {
        assertEquals("With Rahul and 2 others", withWhom(hosting)); assertEquals("Your room is open", withWhom(hosting.copy(people = listOf(ankit))))
        assertEquals("With Ankit and Sam", withWhom(guest)); assertEquals("In Ankit's room", withWhom(guest.copy(people = emptyList())))
    }

    @Test fun aCodeIsFoundInWhateverIsPasted() {
        assertEquals("K7M2QX", codeIn("k7m 2qx")); assertEquals("K7M2QX", codeIn("https://theankitverse.github.io/s/?r=K7M2QX"))
        assertEquals("K7M2QX", codeIn("Listen to music with me on Daydreamin 🎧\nhttps://theankitverse.github.io/s/?r=K7M2QX\n\nOr open Listen together in the app and type K7M2QX"))
        assertEquals("K7M2QX", codeIn("hey, the code is K7M2QX"))
    }

    /** Pictures of each state, to look at (DAYDREAMIN_LOOK=<folder>). */
    @Test fun pictures() {
        val to = File(System.getenv("DAYDREAMIN_LOOK").also { Assume.assumeTrue(it != null) }!!).apply { mkdirs() }
        val dir = Files.createTempDirectory("look").toFile()
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir), 0)
        runBlocking { AppGraph.prefs.setUserName("Ankit") }
        fun look(name: String, w: Int, h: Int, artwork: String?, content: @Composable () -> Unit) = picture(File(to, "$name.png"), w, h) { TogetherSheet(artwork, {}, content) }
        look("lobby", 390, 844, null) { Lobby(signedIn = true) {} }
        look("signed-out", 390, 844, null) { Lobby(signedIn = false) {} }
        look("hosting", 390, 960, song.artworkUrl) { InRoom(hosting) {} }
        look("guest-away", 390, 960, song.artworkUrl) { InRoom(guest.copy(away = Away.PAUSED, inStep = false)) {} }
        look("alone", 360, 720, null) { InRoom(hosting.copy(people = listOf(ankit), song = null, playing = false)) {} }
        picture(File(to, "ways-in.png"), 390, 360) {
            Column(Modifier.background(Color.Black).fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { TogetherButton(room = null); TogetherButton(room = hosting); TogetherButton(room = guest.copy(inStep = false)) }
                TogetherCard(room = null); TogetherCard(room = hosting); TogetherCard(room = guest.copy(away = Away.OWN_SONG))
            }
        }
        picture(File(to, "bars.png"), 390, 250) {
            Column(Modifier.background(Color(0xFF1B2433)).fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                Box(Modifier.fillMaxWidth()) { RoomPill(hosting, Modifier.align(Alignment.Center).padding(horizontal = 50.dp)) }
                Box(Modifier.fillMaxWidth()) { RoomPill(guest.copy(people = listOf(ankit.copy(me = false), rahul.copy(me = true))), Modifier.align(Alignment.Center).padding(horizontal = 50.dp)) }
                Box(Modifier.fillMaxWidth()) { RoomPill(hosting.copy(people = listOf(ankit), song = null), Modifier.align(Alignment.Center).padding(horizontal = 50.dp)) }
            }
        }
        look("tablet", 900, 700, song.artworkUrl) { InRoom(guest.copy(inStep = false)) {} }
        look("small", 320, 568, song.artworkUrl) { InRoom(hosting) {} }
        look("small-lobby", 320, 568, null) { Lobby(signedIn = true) {} }
        look("desktop", 1280, 860, song.artworkUrl) { InRoom(guest) {} }
    }

    /** The phone's Home, with what's popular on it (needs the internet). */
    @Test fun home() {
        val to = File(System.getenv("DAYDREAMIN_LOOK").also { Assume.assumeTrue(it != null) }!!).apply { mkdirs() }
        val dir = Files.createTempDirectory("home").toFile()
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir), 0)
        runBlocking { AppGraph.prefs.setUserName("Ankit") }
        AppGraph.startHomeFeed()
        picture(File(to, "home.png"), 390, 1500, frames = 90) {
            val owner = remember { object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() } }
            val alive = remember { object : LifecycleOwner { override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED } } }
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides alive) { HomeScreen({}, {}, { _, _ -> }, PaddingValues(0.dp)) }
        }
    }

    /** Home, the mini player and Now Playing while in a room. */
    @Test fun inARoom() {
        val to = File(System.getenv("DAYDREAMIN_LOOK").also { Assume.assumeTrue(it != null) }!!).apply { mkdirs() }
        val dir = Files.createTempDirectory("room").toFile()
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir), 0)
        AppGraph.startHomeFeed()
        fun flow(of: Any, name: String) = of.javaClass.getDeclaredField(name).run { isAccessible = true; @Suppress("UNCHECKED_CAST") (get(of) as MutableStateFlow<Any?>) }
        val room = flow(ListenTogether, "_room"); val meta = flow(PlayerController, "_meta"); val before = meta.value
        try {
            room.value = hosting.copy(people = hosting.people.take(2)); meta.value = PlaybackMeta(currentSong = song, isPlaying = true)
            picture(File(to, "mini.png"), 390, 100) { Box(Modifier.background(Color.Black).fillMaxSize().padding(top = 16.dp)) { MiniPlayer(song, true, { 0.4f }, null, onTogglePlay = {}, onNext = {}) {} } }
            picture(File(to, "home-room.png"), 320, 568, frames = 25) { Screen { HomeScreen({}, {}, { _, _ -> }, PaddingValues(0.dp)) } }
            picture(File(to, "playing-room.png"), 390, 844, frames = 40) { Screen { AnimatedVisibility(remember { MutableTransitionState(true) }) { NowPlayingScreen(this, { false }, {}, {}) } } }
            room.value = null
            picture(File(to, "playing.png"), 390, 844, frames = 40) { Screen { AnimatedVisibility(remember { MutableTransitionState(true) }) { NowPlayingScreen(this, { false }, {}, {}) } } }
        } finally { room.value = null; meta.value = before }
    }

    @Composable private fun Screen(content: @Composable () -> Unit) {
        val owner = remember { object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() } }
        val alive = remember { object : LifecycleOwner { override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED } } }
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides alive, content = content)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun picture(to: File, w: Int, h: Int, frames: Int = 14, content: @Composable () -> Unit) {
        val scene = ImageComposeScene(w * 2, h * 2, Density(2f)) { DaydreaminTheme { content() } }
        try { repeat(frames) { scene.render(it * 80_000_000L); Thread.sleep(60) }; to.writeBytes(scene.render(frames * 80_000_000L + 2_000_000_000L).encodeToData()!!.bytes) } finally { scene.close() }
    }
}
