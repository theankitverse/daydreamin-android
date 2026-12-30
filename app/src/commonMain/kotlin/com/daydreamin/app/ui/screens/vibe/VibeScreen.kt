package com.daydreamin.app.ui.screens.vibe

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.Playlist
import com.daydreamin.app.data.recommend.SavedVibe
import com.daydreamin.app.data.recommend.VibeBlend
import com.daydreamin.app.data.recommend.VibeMaker
import com.daydreamin.app.data.recommend.VibeMood
import com.daydreamin.app.data.recommend.Vibes
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.platform.Log
import com.daydreamin.app.platform.isDesktop
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.ui.components.AmbientGlow
import com.daydreamin.app.ui.components.Mosaic
import com.daydreamin.app.ui.components.Share
import com.daydreamin.app.ui.components.SongActions
import com.daydreamin.app.ui.components.SongListRow
import com.daydreamin.app.ui.components.SongMenuAction
import com.daydreamin.app.ui.components.Toaster
import com.daydreamin.app.ui.components.pressable
import com.daydreamin.app.ui.components.uniqueKeys
import com.daydreamin.app.ui.theme.ArtworkLight
import com.daydreamin.app.ui.theme.BgBase
import com.daydreamin.app.ui.theme.BrandPink
import com.daydreamin.app.ui.theme.BrandViolet
import com.daydreamin.app.ui.theme.rememberArtworkLight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The Vibe page's state, and the ways into it from the rest of the app. The vibes themselves are in [Vibes]. */
object Vibe {
    /** Set to bring the page up; whichever shell is on screen (phone or desktop) opens it and clears this. */
    var openRequested by mutableStateOf(false)
    internal var words by mutableStateOf("")
    internal var blend by mutableStateOf(VibeBlend.BALANCED)
    /** Which of [Vibes] the page shows (null: asking). */
    internal var shown by mutableStateOf<String?>(null)
    /** What's being made, by name (null: nothing is). */
    internal var making by mutableStateOf<String?>(null)
    /** The vibe being tuned right now. */
    internal var tuning by mutableStateOf<String?>(null)
    /** What it's being changed to, so the button you tapped lights up at once. */
    internal var tuningTo by mutableStateOf<SavedVibe?>(null)
    internal var tuningDifferent by mutableStateOf(false)
    internal var error by mutableStateOf<String?>(null)
    private var job: Job? = null

    /** The page, ready for a new one. */
    fun ask() { if (making == null) startOver(); openRequested = true }

    fun open(vibe: SavedVibe) { job?.cancel(); making = null; error = null; shown = vibe.id; openRequested = true }

    /** Makes a vibe from [words] (or shows it, if that's the one playing) and opens the page on it. */
    fun make(words: String, title: String = words) {
        val asked = words.trim()
        if (asked.isEmpty()) return
        openRequested = true
        Vibes.state.value.playing?.takeIf { it.id == Vibes.idFor(asked, null) }?.let { open(it); return }
        start(title) { Vibes.make(asked, title, blend = blend) }
    }

    fun like(song: Song) {
        openRequested = true
        start("Like ${song.title}") { Vibes.make("", "Like ${song.title}", from = song, blend = blend) }
    }

    private fun start(title: String, make: suspend () -> SavedVibe) {
        job?.cancel()
        making = title; error = null
        job = AppGraph.appScope.launch {
            try {
                val made = make()
                shown = made.id
                making = null
                // The likeliest first taps start at once.
                made.songs.firstOrNull()?.let { PlayerController.warmUp(it) }
                made.songs.drop(1).take(2).forEach { it.videoId?.let(YouTubeExtractorService::prefetch) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Vibe", "couldn't make '$title': ${e.message}")
                error = "Couldn't put “$title” together. Check your connection, or try other words."
                making = null; shown = null
            }
        }
    }

    /** Changes [vibe] in place; if it's playing, Up Next follows. */
    fun tune(vibe: SavedVibe, blend: VibeBlend = vibe.blend, mood: VibeMood? = vibe.mood, different: Boolean = false) {
        if (tuning != null) return
        tuning = vibe.id
        tuningTo = vibe.copy(blend = blend, mood = mood)
        tuningDifferent = different
        AppGraph.appScope.launch {
            try {
                Vibes.remake(vibe, blend, mood, different)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Vibe", "couldn't tune '${vibe.title}': ${e.message}")
                Toaster.show("Couldn't change it. Check your connection.")
            } finally {
                tuning = null
                tuningTo = null
                tuningDifferent = false
            }
        }
    }

    /** Fresh songs for a vibe saved in the library. */
    fun refresh(playlist: Playlist) {
        val url = playlist.sourceUrl.orEmpty()
        val id = url.removePrefix("vibe:")
        val kept = Vibes.find(id)
        // (Saved by 1.9: "vibe:<words>:<time>".)
        val words = kept?.words ?: if (id.startsWith("w:")) id.drop(2) else if (id.startsWith("s:")) "" else id.substringBeforeLast(':')
        val from = kept?.from ?: if (id.startsWith("s:")) playlist.songs.firstOrNull() else null
        if (words.isBlank() && from == null) return
        Toaster.show("Finding fresh songs for “${playlist.name}”…")
        AppGraph.appScope.launch {
            try {
                val songs = VibeMaker.make(
                    words, kept?.blend ?: VibeBlend.BALANCED, mood = kept?.mood, from = from,
                    avoid = playlist.songs.mapTo(HashSet()) { com.daydreamin.app.data.recommend.Recommender.titleKey(it.title) }, never = kept?.unwanted.orEmpty(),
                )
                SongActions.savePlaylist(playlist.name, songs, url, author = "Vibe")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toaster.show("Couldn't refresh. Check your connection.")
            }
        }
    }

    internal fun startOver() { job?.cancel(); making = null; error = null; shown = null; words = "" }
}

/** Opens the Vibe page when something asks for it. Goes once in each shell. */
@Composable
fun VibeOpener(onOpen: () -> Unit) {
    val asked = Vibe.openRequested
    LaunchedEffect(asked) { if (asked) { Vibe.openRequested = false; onOpen() } }
}

private val Title = TextStyle(fontWeight = FontWeight.Black, fontSize = 34.sp, lineHeight = 39.sp, letterSpacing = (-1).sp, color = Color.White)
private val Body = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, color = Color.White.copy(alpha = 0.72f))
private val Strong = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = Color.White)
private val Small = TextStyle(fontSize = 13.sp, color = Color.White.copy(alpha = 0.62f))
private val DefaultLight = ArtworkLight(BrandViolet, BrandPink)

@Composable
private fun rememberIdeas(): List<String> {
    val mine by produceState<String?>(null) { value = runCatching { VibeMaker.ideaForYou() }.getOrNull() }
    val now = remember { VibeMaker.ideas() }
    return listOfNotNull(mine) + now
}

/** The way in, on Home: the vibe that's on, or ideas for one. */
@Composable
fun VibeCard(modifier: Modifier = Modifier) {
    val ideas = rememberIdeas().take(6)
    val vibes by Vibes.state.collectAsState()
    val playing = vibes.playing
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF3B2A8C), Color(0xFF8A2F6B))))
            .pressable(onClick = { if (playing != null) Vibe.open(playing) else Vibe.ask() }).padding(vertical = 16.dp),
    ) {
        Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(playing?.title ?: "What's the vibe?", style = Strong.copy(fontSize = 19.sp, fontWeight = FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (playing != null) "Your vibe right now. Tap to see or change it" else "Say it in a few words, get a playlist made for you", style = Small.copy(color = Color.White.copy(alpha = 0.8f)))
            }
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
        }
        Row(Modifier.padding(top = 13.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (playing != null) Pill("New vibe") { Vibe.ask() }
            ideas.forEach { idea -> Pill(idea) { Vibe.make(idea) } }
        }
    }
}

/** The vibes you've made, to go back to. */
@Composable
fun VibeShelf(vibes: List<SavedVibe>, contentPadding: PaddingValues, size: Dp = 132.dp) {
    LazyRow(contentPadding = contentPadding, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items(vibes, key = { it.id }) { v ->
            Column(Modifier.width(size).pressable(onClick = { Vibe.open(v) })) {
                Mosaic(v.songs, size)
                Text(v.title, style = Strong.copy(fontSize = 14.sp), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
                Text("${v.songs.size} songs", style = Small.copy(fontSize = 12.sp), maxLines = 1)
            }
        }
    }
}

/** In Search, for words that read like a mood: a vibe instead of a list of songs with those words in the title. */
@Composable
fun VibeSuggestion(typed: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Brush.linearGradient(listOf(Color(0xFF3B2A8C), Color(0xFF8A2F6B))))
            .pressable(onClick = { Vibe.make(typed) }).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text("Make a vibe of “${typed.trim()}”", style = Strong, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("A playlist that fits, made for you", style = Small.copy(color = Color.White.copy(alpha = 0.8f)), maxLines = 1)
        }
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Color.White.copy(alpha = 0.7f))
    }
}

/** Beside Up Next, while a vibe is on: which one, and how to steer it from there. */
@Composable
fun VibeStrip(modifier: Modifier = Modifier, ink: Color = Color.White, onInk: Color = Color.Black) {
    val state by Vibes.state.collectAsState()
    val vibe = state.playing ?: return
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(ink.copy(alpha = 0.07f)).padding(vertical = 12.dp)) {
        Row(Modifier.fillMaxWidth().pressable(onClick = { Vibe.open(vibe) }).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(vibe.title, style = Strong.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (Vibe.tuning == vibe.id) "Changing what's next…" else "Keeps going in this vibe", style = Small.copy(color = ink.copy(alpha = 0.62f), fontSize = 12.sp), maxLines = 1)
            }
            Icon(Icons.Rounded.ChevronRight, contentDescription = "Open this vibe", tint = ink.copy(alpha = 0.45f), modifier = Modifier.size(20.dp))
        }
        Tuner(vibe, ink, onInk, PaddingValues(horizontal = 14.dp), Modifier.padding(top = 10.dp))
    }
}

/** Steers a vibe: calmer, livelier, what you know, what you don't, or simply something else. Tap a lit one to undo it. */
@Composable
private fun Tuner(vibe: SavedVibe, ink: Color, onInk: Color, padding: PaddingValues, modifier: Modifier = Modifier) {
    val busy = Vibe.tuning == vibe.id
    val to = Vibe.tuningTo?.takeIf { busy } ?: vibe
    val different = busy && Vibe.tuningDifferent
    // What was tapped lights up and breathes until the new songs are in; the rest wait, dimmed.
    val breath = if (busy) rememberInfiniteTransition(label = "tuning").animateFloat(1f, 0.55f, infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "tuning") else null
    fun Modifier.waiting(lit: Boolean) = if (breath == null) this else graphicsLayer { alpha = if (lit) breath.value else 0.4f }
    Row(modifier.horizontalScroll(rememberScrollState()).padding(padding), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        VibeMood.entries.forEach { m ->
            Chip(m.label, to.mood == m, ink, onInk, Modifier.waiting(to.mood == m && vibe.mood != m)) { Vibe.tune(vibe, mood = m.takeIf { vibe.mood != m }) }
        }
        listOf(VibeBlend.FAMILIAR, VibeBlend.FRESH).forEach { b ->
            Chip(b.label, to.blend == b, ink, onInk, Modifier.waiting(to.blend == b && vibe.blend != b)) { Vibe.tune(vibe, blend = if (vibe.blend == b) VibeBlend.BALANCED else b) }
        }
        Chip("Different songs", different, ink, onInk, Modifier.waiting(different)) { Vibe.tune(vibe, different = true) }
    }
}

@Composable
private fun Chip(label: String, on: Boolean, ink: Color, onInk: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(50)).background(if (on) ink else ink.copy(alpha = 0.12f)).pressable(onClick = onClick).padding(horizontal = 13.dp, vertical = 8.dp)) {
        Text(label, style = Strong.copy(fontSize = 13.sp, color = if (on) onInk else ink), maxLines = 1)
    }
}

/**
 * The Vibe page: ask for one, watch it being made, then play it, tune it and keep it. An ordinary
 * page of the app: the player stays under it, and its songs are the same rows as everywhere else
 * ([row] lets the desktop give them its right-click menu).
 */
@Composable
fun VibePage(
    contentPadding: PaddingValues,
    onBack: (() -> Unit)?,
    onOpenPlayer: () -> Unit,
    row: @Composable (Song, onPlay: () -> Unit, onRemove: () -> Unit, content: @Composable () -> Unit) -> Unit = { _, _, _, content -> content() },
) {
    val vibes by Vibes.state.collectAsState()
    val vibe = vibes.recent.firstOrNull { it.id == Vibe.shown }
    val lead = vibe?.songs?.firstOrNull()?.takeIf { Vibe.making == null }
    val light = rememberArtworkLight(lead?.let { it.cover.ifBlank { it.artworkUrl } }, fallback = DefaultLight)
    val stage = when { Vibe.making != null -> 1; vibe != null -> 2; else -> 0 }
    Box(Modifier.fillMaxSize().background(BgBase), contentAlignment = Alignment.TopCenter) {
        AmbientGlow(light = light, scrollY = { 0f })
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize().statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) Circle(Icons.Rounded.ChevronLeft, "Back", onClick = onBack)
                Spacer(Modifier.weight(1f))
                if (stage != 0) Pill("New vibe") { Vibe.startOver() }
            }
            AnimatedContent(stage, transitionSpec = { fadeIn(tween(260, delayMillis = 60)) togetherWith fadeOut(tween(120)) }, label = "vibeStage", modifier = Modifier.weight(1f)) { s ->
                when (s) {
                    0 -> Ask(vibes.recent, contentPadding)
                    1 -> Making()
                    else -> vibe?.let { Made(it, vibes.playingId == it.id, contentPadding, onOpenPlayer, row) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Ask(recent: List<SavedVibe>, contentPadding: PaddingValues) {
    val focus = LocalFocusManager.current
    val field = remember { FocusRequester() }
    val meta = PlayerController.meta.collectAsState()
    val current by remember { derivedStateOf { meta.value.currentSong } }
    if (isDesktop) LaunchedEffect(Unit) { runCatching { field.requestFocus() } }
    fun go() { focus.clearFocus(); Vibe.make(Vibe.words) }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(bottom = contentPadding.calculateBottomPadding())) {
      Column(Modifier.padding(horizontal = 24.dp)) {
          Spacer(Modifier.height(18.dp))
          Text("What's the vibe?", style = Title)
          Spacer(Modifier.height(8.dp))
          Text("A mood, a moment, a place, a language, or all of them at once.", style = Body)
          Spacer(Modifier.height(22.dp))
          Row(
              Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = 0.1f)).border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(18.dp)).padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
          ) {
              Box(Modifier.weight(1f)) {
                  if (Vibe.words.isEmpty()) Text("Rainy night drive in Hindi", style = Strong.copy(fontSize = 17.sp, fontWeight = FontWeight.Normal, color = Color.White.copy(alpha = 0.4f)), maxLines = 1, overflow = TextOverflow.Ellipsis)
                  BasicTextField(
                      value = Vibe.words, onValueChange = { Vibe.words = it.take(80) }, singleLine = true,
                      textStyle = Strong.copy(fontSize = 17.sp), cursorBrush = SolidColor(Color.White),
                      keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Go),
                      keyboardActions = KeyboardActions(onAny = { go() }),
                      modifier = Modifier.fillMaxWidth().focusRequester(field),
                  )
              }
              Spacer(Modifier.width(8.dp))
              com.daydreamin.app.platform.rememberVoiceInput("What's the vibe?") { said -> Vibe.words = said.take(80); go() }?.let { listen ->
                  Box(Modifier.size(42.dp).clip(CircleShape).pressable(onClick = { focus.clearFocus(); listen() }), contentAlignment = Alignment.Center) {
                      Icon(Icons.Rounded.Mic, contentDescription = "Say it", tint = Color.White, modifier = Modifier.size(22.dp))
                  }
                  Spacer(Modifier.width(4.dp))
              }
              Box(Modifier.size(42.dp).clip(CircleShape).background(if (Vibe.words.isBlank()) Color.White.copy(alpha = 0.14f) else Color.White).pressable(onClick = ::go), contentAlignment = Alignment.Center) {
                  Icon(Icons.Rounded.AutoAwesome, contentDescription = "Make it", tint = if (Vibe.words.isBlank()) Color.White else Color.Black, modifier = Modifier.size(20.dp))
              }
          }
          Vibe.error?.let { Spacer(Modifier.height(12.dp)); Text(it, style = Body.copy(color = Color(0xFFFFB3B3))) }
          Spacer(Modifier.height(18.dp))
          BlendPicker()
          Spacer(Modifier.height(28.dp))
          Text("Or try one of these", style = Small)
          Spacer(Modifier.height(10.dp))
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
              current?.let { song -> Pill("Like ${song.title.let { if (it.length > 26) it.take(25).trim() + "…" else it }}", Icons.Rounded.AutoAwesome) { focus.clearFocus(); Vibe.like(song) } }
              rememberIdeas().forEach { idea -> Pill(idea) { focus.clearFocus(); Vibe.make(idea) } }
          }
      }
      if (recent.isNotEmpty()) {
          Text("Your vibes", style = Strong.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold), modifier = Modifier.padding(start = 24.dp, top = 32.dp, bottom = 12.dp))
          VibeShelf(recent, PaddingValues(horizontal = 24.dp))
      }
      Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun BlendPicker() {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.09f)).padding(4.dp)) {
        VibeBlend.entries.forEach { b ->
            val on = Vibe.blend == b
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(50)).background(if (on) Color.White else Color.Transparent).pressable(onClick = { Vibe.blend = b }).padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) { Text(b.label, style = Strong.copy(fontSize = 13.sp, color = if (on) Color.Black else Color.White), maxLines = 1) }
        }
    }
}

@Composable
private fun Making() {
    val steps = remember { listOf("Reading the room", "Listening to playlists that fit", "Finding what they agree on", "Adding your taste") }
    var step by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { while (step < steps.lastIndex) { delay(1_300); step++ } }
    val pulse by rememberInfiniteTransition(label = "vibePulse").animateFloat(0f, 1f, infiniteRepeatable(tween(1_800, easing = LinearEasing)), label = "vibePulseValue")
    Column(Modifier.fillMaxSize().padding(bottom = 60.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(Modifier.size(190.dp), contentAlignment = Alignment.Center) {
            repeat(3) { i ->
                Box(Modifier.size(170.dp).graphicsLayer { val t = (pulse + i / 3f) % 1f; scaleX = 0.35f + 0.75f * t; scaleY = scaleX; alpha = (1f - t) * 0.55f }.border(2.dp, Color.White, CircleShape))
            }
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = Color.White, modifier = Modifier.size(44.dp))
        }
        Spacer(Modifier.height(20.dp))
        Text("“${Vibe.making ?: ""}”", style = Title.copy(fontSize = 25.sp, lineHeight = 30.sp, textAlign = TextAlign.Center), modifier = Modifier.padding(horizontal = 32.dp))
        Spacer(Modifier.height(8.dp))
        AnimatedContent(step, transitionSpec = { fadeIn(tween(240)) togetherWith fadeOut(tween(160)) }, label = "vibeStep") { Text(steps[it], style = Body) }
    }
}

@Composable
private fun Made(
    vibe: SavedVibe, isOn: Boolean, contentPadding: PaddingValues, onOpenPlayer: () -> Unit,
    row: @Composable (Song, () -> Unit, () -> Unit, @Composable () -> Unit) -> Unit,
) {
    val songs = vibe.songs
    val meta = PlayerController.meta.collectAsState()
    val current by remember { derivedStateOf { meta.value.currentSong?.playId } }
    val playing by remember { derivedStateOf { meta.value.isPlaying } }
    val library by AppGraph.prefs.playlists.collectAsState(initial = emptyList())
    val downloadedIds by AppGraph.prefs.downloadedPlaylists.collectAsState(initial = emptySet())
    val url = "vibe:" + vibe.id
    val saved = library.firstOrNull { it.sourceUrl == url }
    // Saved, and still the same songs: after tuning it, saving again updates the copy in the library.
    val upToDate = saved != null && remember(saved, songs) { saved.songs.mapTo(HashSet()) { it.playId } == songs.mapTo(HashSet()) { it.playId } }
    fun save() = SongActions.savePlaylist(vibe.title, songs, url, author = "Vibe")
    val list = rememberLazyListState()
    LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding() + 24.dp)) {
        item(key = "head") {
            Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Mosaic(songs, 124.dp)
                Column(Modifier.weight(1f).padding(start = 16.dp)) {
                    Text(if (isOn) "PLAYING NOW" else "YOUR VIBE", style = Small.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp))
                    Text(vibe.title, style = Title.copy(fontSize = 25.sp, lineHeight = 29.sp), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    val minutes = songs.sumOf { it.duration } / 60
                    Text("${songs.size} songs" + if (minutes > 0) " · ${if (minutes >= 60) "${minutes / 60} hr ${minutes % 60} min" else "$minutes min"}" else "", style = Small)
                }
            }
        }
        item(key = "actions") {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                val on = isOn && playing
                Action(if (on) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (on) "Pause" else "Play", Modifier.width(118.dp)) { if (isOn) PlayerController.togglePlayPause() else Vibes.play(vibe) }
                Circle(Icons.Rounded.Shuffle, "Shuffle play") { Vibes.play(vibe, shuffled = true) }
                Circle(if (upToDate) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder, if (upToDate) "In your library" else if (saved != null) "Update it in your library" else "Save to your library") {
                    if (upToDate) Toaster.show("Already in your library") else save()
                }
                val kept = saved != null && saved.id in downloadedIds
                Circle(if (kept) Icons.Rounded.DownloadDone else Icons.Rounded.Download, if (kept) "Downloaded" else "Download") {
                    AppGraph.appScope.launch {
                        if (kept) { AppGraph.prefs.setPlaylistDownloaded(saved!!.id, false); return@launch }
                        // Downloads belong to a playlist in the library, so it's saved there first.
                        if (!upToDate) save()
                        val copy = AppGraph.prefs.playlists.first { all -> all.any { it.sourceUrl == url } }.first { it.sourceUrl == url }
                        AppGraph.prefs.setPlaylistDownloaded(copy.id, true)
                    }
                }
                Circle(Icons.Rounded.Share, "Share") { Share.playlist(Playlist(id = vibe.id, name = vibe.title, songs = songs, sourceUrl = url, author = "Vibe")) }
            }
        }
        item(key = "tune") { Tuner(vibe, Color.White, Color.Black, PaddingValues(horizontal = 20.dp), Modifier.padding(top = 16.dp, bottom = 12.dp)) }
        val keys = songs.uniqueKeys { it.playId }
        itemsIndexed(songs, key = { i, _ -> keys[i] }) { i, song ->
            val play = { if (song.playId == current) onOpenPlayer() else Vibes.play(vibe, at = i) }
            val remove = { Vibes.remove(vibe, song); Toaster.show("Won't come up in this vibe again") }
            Box(Modifier.animateItem()) {
                row(song, play, remove) {
                    SongListRow(song, isCurrent = song.playId == current, isPlaying = playing, onClick = play, extra = listOf(SongMenuAction("Not for this vibe", Icons.Rounded.RemoveCircleOutline, destructive = true, onClick = remove)))
                }
            }
        }
        item(key = "more") { Text("When these run out, more of the same vibe follows.", style = Small.copy(textAlign = TextAlign.Center), modifier = Modifier.fillMaxWidth().padding(24.dp)) }
    }
}

@Composable
private fun Action(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(50)).background(Color.White).pressable(onClick = onClick).padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, tint = Color.Black, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, style = Strong.copy(fontSize = 14.sp, color = Color.Black), maxLines = 1)
    }
}

@Composable
private fun Pill(label: String, icon: ImageVector? = null, onClick: () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.15f)).pressable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(15.dp)); Spacer(Modifier.width(6.dp)) }
        Text(label, style = Strong.copy(fontSize = 13.sp), maxLines = 1)
    }
}

@Composable
private fun Circle(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(Modifier.size(42.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f)).pressable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = description, tint = Color.White, modifier = Modifier.size(22.dp))
    }
}
