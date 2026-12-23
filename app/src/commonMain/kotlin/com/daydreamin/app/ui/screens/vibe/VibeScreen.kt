package com.daydreamin.app.ui.screens.vibe

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.recommend.Recommender
import com.daydreamin.app.data.recommend.VibeBlend
import com.daydreamin.app.data.recommend.VibeMaker
import com.daydreamin.app.platform.BackHandler
import com.daydreamin.app.platform.Log
import com.daydreamin.app.platform.isDesktop
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.ui.components.Artwork
import com.daydreamin.app.ui.components.Mosaic
import com.daydreamin.app.ui.components.SongActions
import com.daydreamin.app.ui.components.pressable
import com.daydreamin.app.ui.theme.BrandPink
import com.daydreamin.app.ui.theme.BrandViolet
import com.daydreamin.app.ui.theme.rememberArtworkLight
import com.daydreamin.app.ui.theme.ArtworkLight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The vibe being made or shown. Kept while the app runs, so closing the screen doesn't lose it. */
object Vibe {
    internal var open by mutableStateOf(false)
    internal var words by mutableStateOf("")
    internal var blend by mutableStateOf(VibeBlend.BALANCED)
    /** What [songs] were made from (null: nothing made yet). */
    internal var madeFor by mutableStateOf<String?>(null)
    internal var songs by mutableStateOf<List<Song>>(emptyList())
    internal var working by mutableStateOf(false)
    internal var error by mutableStateOf<String?>(null)
    internal var saved by mutableStateOf(false)
    private var offered = emptySet<String>()
    private var job: Job? = null

    /** Opens the screen; with [idea], starts on it straight away. */
    fun show(idea: String? = null) {
        open = true
        if (idea != null) make(idea)
    }

    /** [again]: the same words, but songs not offered for them yet. */
    internal fun make(idea: String = words, again: Boolean = false) {
        val asked = idea.trim()
        if (asked.isEmpty()) return
        words = asked
        working = true; error = null; saved = false
        job?.cancel()
        if (!again || asked != madeFor) offered = emptySet() else offered = offered + songs.map { Recommender.titleKey(it.title) }
        job = AppGraph.appScope.launch {
            try {
                val made = VibeMaker.make(asked, blend, avoid = offered)
                songs = made; madeFor = asked
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Vibe", "couldn't make '$asked': ${e.message}")
                error = "Couldn't put that one together. Check your connection, or try other words."
            }
            working = false
        }
    }

    internal fun startOver() { job?.cancel(); working = false; error = null; madeFor = null; songs = emptyList(); words = "" }
}

private val Title = TextStyle(fontWeight = FontWeight.Black, fontSize = 34.sp, lineHeight = 39.sp, letterSpacing = (-1).sp, color = Color.White)
private val Body = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, color = Color.White.copy(alpha = 0.72f))
private val Strong = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = Color.White)
private val Small = TextStyle(fontSize = 13.sp, color = Color.White.copy(alpha = 0.62f))

/** The way in, on Home. */
@Composable
fun VibeCard(modifier: Modifier = Modifier) {
    val ideas = remember { VibeMaker.ideas().take(5) }
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF3B2A8C), Color(0xFF8A2F6B))))
            .pressable(onClick = { Vibe.show() }).padding(vertical = 16.dp),
    ) {
        Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("What's the vibe?", style = Strong.copy(fontSize = 19.sp, fontWeight = FontWeight.Bold))
                Text("Say it in a few words, get a playlist made for you", style = Small.copy(color = Color.White.copy(alpha = 0.8f)))
            }
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
        }
        Row(Modifier.padding(top = 13.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ideas.forEach { idea -> Pill(idea) { Vibe.show(idea) } }
        }
    }
}

/** Goes once at the root of the app's window. */
@Composable
fun VibeHost() {
    if (Vibe.open) VibeScreen(onClose = { Vibe.open = false })
}

@Composable
private fun VibeScreen(onClose: () -> Unit) {
    BackHandler { onClose() }
    val drift by rememberInfiniteTransition(label = "vibeDrift").animateFloat(0f, 1f, infiniteRepeatable(tween(9_000, easing = LinearEasing), RepeatMode.Reverse), label = "vibeDriftValue")
    val lead = Vibe.songs.firstOrNull()?.takeIf { !Vibe.working }
    val light = rememberArtworkLight(lead?.let { it.cover.ifBlank { it.artworkUrl } }, fallback = ArtworkLight(BrandViolet, BrandPink))
    val one by animateColorAsState(light.key, tween(800), label = "vibeOne")
    val two by animateColorAsState(light.fill, tween(800), label = "vibeTwo")
    Box(
        Modifier.fillMaxSize().background(Color(0xFF08080D)).pointerInput(Unit) { detectTapGestures { } }.drawBehind {
            // (The moving light is only drawn, so nothing recomposes for it.)
            drawRect(Brush.radialGradient(listOf(one.copy(alpha = 0.55f), Color.Transparent), center = Offset(size.width * (0.1f + 0.4f * drift), 0f), radius = size.maxDimension * 0.7f))
            drawRect(Brush.radialGradient(listOf(two.copy(alpha = 0.35f), Color.Transparent), center = Offset(size.width * (0.95f - 0.4f * drift), size.height), radius = size.maxDimension * 0.6f))
        },
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().widthIn(max = 640.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Circle(Icons.Rounded.Close, "Close", onClose)
                Spacer(Modifier.weight(1f))
                if (Vibe.madeFor != null || Vibe.working) Pill("New vibe") { Vibe.startOver() }
            }
            val stage = when { Vibe.working -> 1; Vibe.madeFor != null && Vibe.error == null -> 2; else -> 0 }
            AnimatedContent(stage, transitionSpec = { fadeIn(tween(260, delayMillis = 60)) togetherWith fadeOut(tween(120)) }, label = "vibeStage", modifier = Modifier.weight(1f)) { s ->
                when (s) { 0 -> Ask(); 1 -> Making(); else -> Made() }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Ask() {
    val focus = LocalFocusManager.current
    val field = remember { FocusRequester() }
    if (isDesktop) LaunchedEffect(Unit) { runCatching { field.requestFocus() } }
    fun go() { focus.clearFocus(); Vibe.make() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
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
            remember { VibeMaker.ideas() }.forEach { idea -> Pill(idea) { focus.clearFocus(); Vibe.make(idea) } }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun BlendPicker(onChange: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.09f)).padding(4.dp)) {
        VibeBlend.entries.forEach { b ->
            val on = Vibe.blend == b
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(50)).background(if (on) Color.White else Color.Transparent).pressable(onClick = { if (!on) { Vibe.blend = b; onChange() } }).padding(vertical = 9.dp),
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
        Text("“${Vibe.words}”", style = Title.copy(fontSize = 25.sp, lineHeight = 30.sp, textAlign = TextAlign.Center), modifier = Modifier.padding(horizontal = 32.dp))
        Spacer(Modifier.height(8.dp))
        AnimatedContent(step, transitionSpec = { fadeIn(tween(240)) togetherWith fadeOut(tween(160)) }, label = "vibeStep") { Text(steps[it], style = Body) }
    }
}

@Composable
private fun Made() {
    val songs = Vibe.songs
    val name = Vibe.madeFor.orEmpty().replaceFirstChar { it.uppercase() }
    val meta = PlayerController.meta.collectAsState()
    val current by remember { derivedStateOf { meta.value.currentSong?.playId } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        item(key = "head") {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Mosaic(songs, 112.dp)
                Column(Modifier.weight(1f).padding(start = 16.dp)) {
                    Text(name, style = Title.copy(fontSize = 25.sp, lineHeight = 29.sp), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    val minutes = songs.sumOf { it.duration } / 60
                    Text("${songs.size} songs" + if (minutes > 0) " · ${if (minutes >= 60) "${minutes / 60} hr ${minutes % 60} min" else "$minutes min"}" else "", style = Small)
                }
            }
        }
        item(key = "actions") {
            Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action(Icons.Rounded.PlayArrow, "Play", Modifier.weight(1f), solid = true) { PlayerController.playFromList(songs, 0) }
                Action(if (Vibe.saved) Icons.Rounded.Check else Icons.AutoMirrored.Rounded.PlaylistAdd, if (Vibe.saved) "Saved" else "Save", Modifier.weight(1f)) {
                    if (!Vibe.saved) { SongActions.savePlaylist(name, songs, "vibe:${name.lowercase()}:${System.currentTimeMillis()}", author = "Vibe"); Vibe.saved = true }
                }
                Action(Icons.Rounded.Refresh, "Different", Modifier.weight(1f)) { Vibe.make(name, again = true) }
            }
        }
        item(key = "blend") { Box(Modifier.padding(top = 12.dp, bottom = 10.dp)) { BlendPicker(onChange = { Vibe.make(name) }) } }
        itemsIndexed(songs, key = { _, s -> s.playId }) { i, song ->
            val playing = song.playId == current
            Row(
                Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (playing) Color.White.copy(alpha = 0.12f) else Color.Transparent)
                    .pressable(onClick = { PlayerController.playFromList(songs, i) }).padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(url = song.cover.ifBlank { song.artworkUrl }, shape = RoundedCornerShape(8.dp), modifier = Modifier.size(48.dp))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(song.title, style = Strong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(song.artist, style = Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Box(Modifier.size(38.dp).clip(CircleShape).pressable(onClick = { Vibe.songs = Vibe.songs.filterNot { it.playId == song.playId }; Vibe.saved = false }), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Close, contentDescription = "Remove ${song.title}", tint = Color.White.copy(alpha = 0.5f), modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun Action(icon: ImageVector, label: String, modifier: Modifier, solid: Boolean = false, onClick: () -> Unit) {
    val ink = if (solid) Color.Black else Color.White
    Row(
        modifier.clip(RoundedCornerShape(50)).background(if (solid) Color.White else Color.White.copy(alpha = 0.13f)).pressable(onClick = onClick).padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, style = Strong.copy(fontSize = 14.sp, color = ink), maxLines = 1)
    }
}

@Composable
private fun Pill(label: String, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.15f)).pressable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text(label, style = Strong.copy(fontSize = 13.sp), maxLines = 1)
    }
}

@Composable
private fun Circle(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(Modifier.size(42.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f)).pressable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = description, tint = Color.White, modifier = Modifier.size(22.dp))
    }
}
