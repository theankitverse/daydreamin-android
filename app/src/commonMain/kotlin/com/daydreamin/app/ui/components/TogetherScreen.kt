package com.daydreamin.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.cloud.CloudException
import com.daydreamin.app.data.devices.MyDevices
import com.daydreamin.app.data.share.ShareLinks
import com.daydreamin.app.data.share.SharedLink
import com.daydreamin.app.data.together.Away
import com.daydreamin.app.data.together.Cheer
import com.daydreamin.app.data.together.ListenTogether
import com.daydreamin.app.data.together.Person
import com.daydreamin.app.data.together.Room
import com.daydreamin.app.platform.BackHandler
import com.daydreamin.app.platform.Haptic
import com.daydreamin.app.platform.isDesktop
import com.daydreamin.app.platform.rememberHaptics
import com.daydreamin.app.platform.shareText
import com.daydreamin.app.ui.navigation.NavCommands
import com.daydreamin.app.ui.theme.ArtworkLight
import com.daydreamin.app.ui.theme.BrandPink
import com.daydreamin.app.ui.theme.BrandViolet
import com.daydreamin.app.ui.theme.Glass
import com.daydreamin.app.ui.theme.Motion
import com.daydreamin.app.ui.theme.Radius
import com.daydreamin.app.ui.theme.Success
import com.daydreamin.app.ui.theme.Warning
import com.daydreamin.app.ui.theme.glass
import com.daydreamin.app.ui.theme.rememberArtworkLight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Opens Listen together from anywhere: the room you're in, or where you start or join one. */
object TogetherFlow {
    var open by mutableStateOf(false)
    /** From a friend's link: joined as soon as you're signed in. */
    var invite by mutableStateOf<String?>(null)
    fun show() { open = true }
    fun join(code: String) { invite = code; open = true }
}

private val Ink = Color.White
private val Soft = Color.White.copy(alpha = 0.66f)
private val DefaultLight = ArtworkLight(BrandViolet, BrandPink)

/** What a menu entry says: what it is, or the room you're in. */
@Composable
fun togetherLabel(): String {
    val room by ListenTogether.room.collectAsState()
    return room?.let(::withWhom) ?: "Listen together"
}

/** "With Rahul and 2 others". */
internal fun withWhom(room: Room): String {
    val others = room.people.filterNot { it.me }.map { it.name }
    return when (others.size) {
        0 -> if (room.hosting) "Your room is open" else "In ${room.hostName.ifBlank { "a" }}'s room"
        1 -> "With ${others[0]}"
        2 -> "With ${others[0]} and ${others[1]}"
        else -> "With ${others[0]} and ${others.size - 1} others"
    }
}

private fun invitation(code: String) = "Listen to music with me on Daydreamin 🎧\n${ShareLinks.forRoom(code)}\n\nOr open Listen together in the app and type $code"

/** A code, a link with one, or a whole message around either. */
internal fun codeIn(typed: String): String {
    (ShareLinks.parse(typed) as? SharedLink.Room)?.let { return it.code }
    if (typed.length > 9) Regex("\\b[A-HJ-NP-Z2-9]{${ListenTogether.CODE_LENGTH}}\\b").findAll(typed).lastOrNull()?.let { return it.value }
    return ListenTogether.cleanCode(typed)
}

@Composable
fun TogetherHost() {
    val room by ListenTogether.room.collectAsState()
    val account by Account.state.collectAsState()
    val close = { TogetherFlow.open = false; TogetherFlow.invite = null }
    // A friend's link opened while you're in a room already. (With no room, the lobby takes it.)
    val invite = TogetherFlow.invite
    LaunchedEffect(invite, room?.code) {
        val here = room ?: return@LaunchedEffect
        if (invite == null) return@LaunchedEffect
        TogetherFlow.invite = null
        if (invite == here.code) return@LaunchedEffect
        if (here.hosting && here.people.size > 1) { Toaster.show("You're hosting a room. End it first to join your friend's", durationMs = 4_000); return@LaunchedEffect }
        AppGraph.appScope.launch {
            try { ListenTogether.join(invite) } catch (e: CancellationException) { throw e } catch (e: Exception) { Toaster.show((e as? CloudException)?.message ?: "Couldn't connect. Check your internet and try again.", durationMs = 4_000) }
        }
    }
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(TogetherFlow.open, enter = fadeIn(tween(220)) + slideInVertically(spring(dampingRatio = 0.9f, stiffness = 380f)) { it / 8 }, exit = fadeOut(tween(180)) + slideOutVertically(tween(220)) { it / 10 }) {
            BackHandler { close() }
            TogetherSheet(room?.song?.artworkUrl, close) {
                AnimatedContent(room == null, transitionSpec = { fadeIn(tween(260, 80)) togetherWith fadeOut(tween(120)) }, label = "together") { lobby ->
                    if (lobby) Lobby(signedIn = account.email != null, onClose = close) else room?.let { InRoom(it, close) }
                }
            }
        }
        if (room != null) CheerLayer()
    }
}

/** The whole screen on a phone, a panel over the page in a wide window; in the light of the song that's on. */
@Composable
internal fun TogetherSheet(artwork: String?, onClose: () -> Unit, content: @Composable () -> Unit) {
    val light = rememberArtworkLight(artwork, DefaultLight)
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }, contentAlignment = Alignment.Center) {
        val wide = maxWidth >= 720.dp
        if (wide) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).pointerInput(Unit) { detectTapGestures { onClose() } })
        val shape = RoundedCornerShape(if (wide) 28.dp else 0.dp)
        Box(
            Modifier.then(if (wide) Modifier.padding(24.dp).width(460.dp).heightIn(max = 780.dp).fillMaxHeight().shadow(40.dp, shape).pointerInput(Unit) { detectTapGestures { } } else Modifier.fillMaxSize())
                .clip(shape).background(Color(0xFF08080D)),
        ) {
            ArtworkBackdrop(url = artwork, blur = 36.dp, tiny = true, modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0.55f })
            Box(
                Modifier.fillMaxSize().drawBehind {
                    drawRect(Brush.radialGradient(0f to light.key.copy(alpha = 0.50f), 1f to Color.Transparent, center = Offset(size.width * 0.1f, 0f), radius = size.width * 1.25f))
                    drawRect(Brush.radialGradient(0f to light.fill.copy(alpha = 0.34f), 1f to Color.Transparent, center = Offset(size.width, size.height * 0.4f), radius = size.width * 1.05f))
                    drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.10f), 0.5f to Color.Black.copy(alpha = 0.38f), 1f to Color.Black.copy(alpha = 0.82f)))
                }.then(if (wide) Modifier.border(0.8.dp, Color.White.copy(alpha = 0.14f), shape) else Modifier),
            )
            Box(if (wide) Modifier.fillMaxSize() else Modifier.fillMaxSize().safeDrawingPadding()) { content() }
            // (On a phone this covers the page, and with it the place confirmations are shown.)
            if (!isDesktop) ToastHost(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(bottom = 16.dp))
        }
    }
}

// ---------------------------------------------------------------- starting and joining

@Composable
internal fun Lobby(signedIn: Boolean, onClose: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf<String?>(null) } // what's being done: "start" or "join"
    var said by remember { mutableStateOf<String?>(null) }
    val last by ListenTogether.last.collectAsState(null)
    fun run(what: String, work: suspend () -> Unit) {
        if (busy != null) return
        busy = what; said = null
        AppGraph.appScope.launch {
            try { work() } catch (e: CancellationException) { throw e } catch (e: CloudException) { said = e.message; code = "" }
            catch (e: Exception) { said = "Couldn't connect. Check your internet and try again." } finally { busy = null }
        }
    }
    val invite = TogetherFlow.invite
    LaunchedEffect(invite, signedIn) { if (invite != null && signedIn) { TogetherFlow.invite = null; code = invite; run("join") { ListenTogether.join(invite) } } }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp)) { GlassIconButton(Icons.Rounded.ExpandMore, "Close", onClose) }
        Orbit(Modifier.padding(top = 4.dp).size(236.dp))
        Text("Listen together", style = MaterialTheme.typography.displaySmall, color = Ink, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 10.dp))
        Text(
            if (invite != null) "A friend invited you. Sign in, and you're in the room." else "The same song at the same moment with your friends, wherever they are.",
            style = MaterialTheme.typography.bodyLarge, color = Soft, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp).widthIn(max = 320.dp),
        )
        if (!signedIn) {
            BigButton("Sign in to start", Icons.Rounded.Groups, busy = false) { AccountFlow.show() }
            Text("A Daydreamin account is free. Friends in the room only see your first name.", style = MaterialTheme.typography.bodySmall, color = Soft, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 14.dp, bottom = 24.dp).widthIn(max = 300.dp))
            return@Column
        }
        BigButton("Start a room", Icons.Rounded.Groups, busy == "start") { run("start") { ListenTogether.start() } }
        last?.let { l ->
            Text(
                "Back to ${l.hostName.ifBlank { "your friend" }}'s room", style = MaterialTheme.typography.labelLarge, color = Ink,
                modifier = Modifier.padding(top = 12.dp).pressable(onClick = { code = l.code; run("join") { ListenTogether.join(l.code) } }).glass(Radius.pill, Glass.Clear).padding(horizontal = 18.dp, vertical = 11.dp),
            )
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 22.dp), verticalAlignment = Alignment.CenterVertically) {
            val line = Modifier.weight(1f).height(1.dp).background(Color.White.copy(alpha = 0.12f))
            Box(line); Text("or join with a code", style = MaterialTheme.typography.bodySmall, color = Soft, modifier = Modifier.padding(horizontal = 14.dp)); Box(line)
        }
        CodeBoxes(code, busy == "join") { typed ->
            val before = code
            code = codeIn(typed); said = null
            if (code.length == ListenTogether.CODE_LENGTH && code != before) run("join") { ListenTogether.join(code) }
        }
        AnimatedVisibility(said != null || busy == "join") {
            Text(said ?: "Joining…", style = MaterialTheme.typography.bodyMedium, color = if (said != null) Color(0xFFFFB4AB) else Soft, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 16.dp).widthIn(max = 330.dp))
        }
        Spacer(Modifier.height(28.dp))
    }
}

@Composable
private fun BigButton(label: String, icon: ImageVector, busy: Boolean, onClick: () -> Unit) {
    val haptic = rememberHaptics()
    Row(
        Modifier.fillMaxWidth().widthIn(max = 420.dp).height(56.dp).pressable(onClick = { haptic(Haptic.Tap); onClick() }).clip(Radius.pill).background(Color.White),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Color.Black, strokeWidth = 2.dp)
        else {
            Icon(icon, contentDescription = null, tint = Color.Black, modifier = Modifier.size(22.dp))
            Text(label, style = MaterialTheme.typography.titleMedium, color = Color.Black, modifier = Modifier.padding(start = 10.dp))
        }
    }
}

/** You in the middle, and sound going out to friends around you. */
@Composable
private fun Orbit(modifier: Modifier) {
    val beat = rememberInfiniteTransition(label = "orbit").animateFloat(0f, 1f, infiniteRepeatable(tween(4_800, easing = LinearEasing)), label = "orbitBeat")
    BoxWithConstraints(modifier.clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        val r = maxWidth / 2
        Box(
            Modifier.fillMaxSize().drawBehind {
                val t = beat.value
                for (i in 0..2) {
                    val p = (t + i / 3f) % 1f
                    drawCircle(Color.White.copy(alpha = 0.34f * (1f - p) * (p * 6f).coerceAtMost(1f)), radius = size.minDimension * (0.19f + 0.31f * p), style = Stroke(1.6.dp.toPx()))
                }
            },
        )
        UserAvatar(size = 88.dp)
        // (Each on its own spot around you, drifting a little.)
        listOf(
            Triple(-0.70f to -0.46f, Icons.Rounded.Headphones, 0), Triple(0.74f to -0.30f, Icons.Rounded.MusicNote, 1), Triple(-0.42f to 0.76f, Icons.Rounded.Favorite, 2),
        ).forEachIndexed { i, (at, icon, tone) ->
            Box(
                Modifier.offset(r * at.first, r * at.second).graphicsLayer { translationY = kotlin.math.sin((beat.value + i / 3f) * 2 * Math.PI).toFloat() * 5.dp.toPx() }
                    .size(if (i == 1) 50.dp else 44.dp).shadow(12.dp, CircleShape).clip(CircleShape).background(Brush.linearGradient(tones[tone])),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp)) }
        }
    }
}

/** Six boxes that fill as you type; a pasted link or message works too. */
@Composable
private fun CodeBoxes(code: String, busy: Boolean, onChange: (String) -> Unit) {
    BasicTextField(
        value = code, onValueChange = { if (!busy) onChange(it) }, singleLine = true, cursorBrush = SolidColor(Color.Transparent),
        textStyle = MaterialTheme.typography.titleLarge.copy(color = Color.Transparent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Text, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onChange(code) }),
        modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth().semantics { contentDescription = "Room code" },
        decorationBox = { field ->
            Box {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    repeat(ListenTogether.CODE_LENGTH) { i ->
                        val next = i == code.length
                        val edge by animateColorAsState(Color.White.copy(alpha = if (next) 0.55f else if (i < code.length) 0.24f else 0.12f), Motion.settle(), label = "box")
                        Box(Modifier.weight(1f).height(58.dp).clip(RoundedCornerShape(16.dp)).background(Color.White.copy(alpha = if (i < code.length) 0.14f else 0.07f)).border(1.2.dp, edge, RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
                            Text(code.getOrNull(i)?.toString().orEmpty(), style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold), color = Ink.copy(alpha = if (busy) 0.5f else 1f))
                        }
                    }
                }
                Box(Modifier.matchParentSize().graphicsLayer { alpha = 0f }) { field() }
            }
        },
    )
}

// ---------------------------------------------------------------- in the room

@Composable
internal fun InRoom(room: Room, onClose: () -> Unit) {
    val haptic = rememberHaptics()
    val clipboard = LocalClipboardManager.current
    var leaving by remember { mutableStateOf(false) }
    val invite = { haptic(Haptic.Tap); shareText(invitation(room.code), "Invite copied. Paste it to a friend") }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            GlassIconButton(Icons.Rounded.ExpandMore, "Close", onClose)
            StatusPill(room, Modifier.align(Alignment.Center))
            GlassIconButton(Icons.Rounded.PersonAdd, "Invite friends", invite, Modifier.align(Alignment.CenterEnd))
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Stage(room)
            AnimatedVisibility(room.away != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) { OnYourOwn(room) }
            People(room, invite)
            Cheers()
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                InviteCard(room.code, onCopy = { haptic(Haptic.Confirm); clipboard.setText(AnnotatedString(room.code)); Toaster.show("Code copied") }, onShare = invite)
                if (room.hosting) OpenSwitch(room.open) else EchoCard()
            }
            // Leaving takes two taps where it ends it for everyone.
            Text(
                when { !room.hosting -> "Leave room"; leaving -> "Tap again to end it for everyone"; else -> "End room" },
                style = MaterialTheme.typography.labelLarge, color = Color(0xFFFF8A80),
                modifier = Modifier.padding(top = 18.dp).pressable(onClick = {
                    if (room.hosting && !leaving && room.people.size > 1) leaving = true
                    else { haptic(Haptic.Confirm); AppGraph.appScope.launch { ListenTogether.leave() } }
                }).padding(horizontal = 18.dp, vertical = 12.dp),
            )
        }
    }
}

/** How it's going, in two or three words. */
private fun status(room: Room): Pair<String, Color> = when {
    !room.connected -> "Reconnecting…" to Warning
    room.away != null -> "On your own" to Color.White.copy(alpha = 0.5f)
    room.hosting && room.people.size < 2 -> "Waiting for friends" to Color.White.copy(alpha = 0.6f)
    room.song == null -> "Nothing playing yet" to Color.White.copy(alpha = 0.6f)
    !room.playing -> "Paused" to Color.White.copy(alpha = 0.6f)
    room.hosting -> "Live · ${room.people.count { !it.away }} listening" to Success
    room.inStep -> "In sync" to Success
    else -> "Syncing…" to Warning
}

@Composable
private fun StatusPill(room: Room, modifier: Modifier = Modifier) {
    val (words, tone) = status(room)
    val color by animateColorAsState(tone, tween(400), label = "status")
    Row(modifier.height(40.dp).glass(Radius.pill, Glass.Clear).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        LiveDot(color, beating = tone == Success)
        AnimatedContent(words, transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) }, label = "statusWords") {
            Text(it, style = MaterialTheme.typography.labelLarge, color = Ink, maxLines = 1, modifier = Modifier.padding(start = 9.dp))
        }
    }
}

@Composable
internal fun LiveDot(color: Color, beating: Boolean, size: Dp = 8.dp) {
    val beat = if (!beating) null else rememberInfiniteTransition(label = "dot").animateFloat(0f, 1f, infiniteRepeatable(tween(1_800, easing = LinearEasing)), label = "dotBeat")
    Box(Modifier.size(size).drawBehind {
        beat?.value?.let { drawCircle(color.copy(alpha = 0.5f * (1f - it)), radius = this.size.minDimension * (0.5f + 0.9f * it)) }
        drawCircle(color)
    })
}

@Composable
private fun Stage(room: Room) {
    val song = room.song
    Column(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val rest by androidx.compose.animation.core.animateFloatAsState(if (room.playing) 1f else 0.9f, spring(dampingRatio = 0.62f, stiffness = 220f), label = "rest")
        androidx.compose.animation.Crossfade(song?.artworkUrl, animationSpec = tween(500), label = "stage") { url ->
            Box(Modifier.size(208.dp).graphicsLayer { scaleX = rest; scaleY = rest }) {
                val shape = RoundedCornerShape(24.dp)
                if (url != null) Artwork(url, Modifier.fillMaxSize().shadow(30.dp, shape), shape = shape)
                else Box(Modifier.fillMaxSize().glass(shape, Glass.Frosted), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Headphones, contentDescription = null, tint = Color.White.copy(alpha = 0.5f), modifier = Modifier.size(64.dp)) }
            }
        }
        Column(Modifier.padding(horizontal = 28.dp).padding(top = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                song?.title ?: if (room.hosting) "Play something" else "Waiting for ${room.hostName.ifBlank { "the host" }}",
                style = MaterialTheme.typography.titleLarge, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            )
            Text(
                song?.artist ?: if (room.hosting) "Any song you play is heard by everyone here" else "You hear what they play, when they play it",
                style = MaterialTheme.typography.bodyMedium, color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp),
            )
        }
        if (NavCommands.openSearch != null) Row(
            Modifier.padding(top = 14.dp).pressable(onClick = { TogetherFlow.open = false; NavCommands.openSearch?.invoke() }).glass(Radius.pill, Glass.Regular).padding(start = 12.dp, end = 17.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = Ink, modifier = Modifier.size(20.dp))
            Text(if (room.hosting) "Find a song" else "Add songs", style = MaterialTheme.typography.labelLarge, color = Ink, modifier = Modifier.padding(start = 6.dp))
        }
    }
}

/** Paused or playing something of your own while the room goes on. */
@Composable
private fun OnYourOwn(room: Room) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 18.dp).glass(RoundedCornerShape(20.dp), Glass.Frosted).padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (room.away == Away.PAUSED) "You paused. The room plays on." else "You're playing your own music for now.",
            style = MaterialTheme.typography.bodyMedium, color = Ink, modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        Text("Catch up", style = MaterialTheme.typography.labelLarge, color = Color.Black, modifier = Modifier.pressable(onClick = { ListenTogether.catchUp() }).clip(Radius.pill).background(Color.White).padding(horizontal = 17.dp, vertical = 10.dp))
    }
}

private val tones = listOf(
    listOf(Color(0xFF6D5EE8), Color(0xFFA78BFA)), listOf(Color(0xFFDB4C8C), Color(0xFFF59EC4)), listOf(Color(0xFFE2683C), Color(0xFFF7B267)),
    listOf(Color(0xFF1F9E8F), Color(0xFF6EE7C8)), listOf(Color(0xFF2F74D0), Color(0xFF7CC4FF)), listOf(Color(0xFF9A3FC7), Color(0xFFE08BF0)),
)

/** Everyone's color: no two alike (until there are more people than colors), and the same on every device in the room. */
private fun toneOf(person: Person, people: List<Person>) = people.map { it.id }.sorted().indexOf(person.id).coerceAtLeast(0) % tones.size

/** A friend's initial in a color of their own. */
@Composable
internal fun PersonAvatar(person: Person, people: List<Person>, size: Dp, modifier: Modifier = Modifier) {
    if (person.me) { UserAvatar(size = size, modifier = modifier, ring = false, overrideName = person.name); return }
    val colors = tones[toneOf(person, people)]
    Box(modifier.size(size).clip(CircleShape).background(Brush.linearGradient(colors)), contentAlignment = Alignment.Center) {
        Text(person.name.take(1).uppercase(), style = MaterialTheme.typography.titleMedium.copy(fontSize = (size.value * 0.4f).sp), color = Color.White)
    }
}

/** Up to [most] of the people here, overlapping. */
@Composable
fun PeopleStack(people: List<Person>, size: Dp, modifier: Modifier = Modifier, most: Int = 3, edge: Color = Color(0xFF15151C)) {
    Row(modifier.clearAndSetSemantics { }, horizontalArrangement = Arrangement.spacedBy(-(size * 0.32f))) {
        people.sortedBy { it.me }.take(most).forEach { PersonAvatar(it, people, size, Modifier.background(edge, CircleShape).padding(1.5.dp)) }
    }
}

@Composable
private fun People(room: Room, onInvite: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 24.dp)) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).widthIn(min = maxWidth).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.Top,
        ) {
            room.people.forEach { p ->
                key(p.id) {
                    Column(Modifier.width(68.dp).graphicsLayer { alpha = if (p.away) 0.5f else 1f }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Box {
                            PersonAvatar(p, room.people, 54.dp)
                            if (p.host) Box(Modifier.align(Alignment.BottomEnd).offset(3.dp, 3.dp).size(21.dp).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.Star, contentDescription = "Host", tint = Color(0xFF5B3FD6), modifier = Modifier.size(14.dp))
                            }
                        }
                        Text(if (p.me) "You" else p.name, style = MaterialTheme.typography.labelMedium, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 7.dp))
                        Text(if (p.away) "Away" else if (p.host) "Host" else " ", style = MaterialTheme.typography.labelSmall, color = Soft, maxLines = 1)
                    }
                }
            }
            Column(Modifier.width(68.dp).pressable(onClick = onInvite), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(54.dp).drawBehind { drawCircle(Color.White.copy(alpha = 0.4f), radius = size.minDimension / 2 - 1.dp.toPx(), style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())))) },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Rounded.Add, contentDescription = null, tint = Ink, modifier = Modifier.size(24.dp)) }
                Text("Invite", style = MaterialTheme.typography.labelMedium, color = Ink, modifier = Modifier.padding(top = 7.dp))
            }
        }
    }
}

@Composable
private fun Cheers() {
    val haptic = rememberHaptics()
    Row(Modifier.padding(top = 16.dp).glass(Radius.pill, Glass.Clear).padding(horizontal = 8.dp, vertical = 4.dp)) {
        ListenTogether.CHEERS.forEach { emoji ->
            Box(Modifier.size(46.dp).pressable(onClick = { haptic(Haptic.Tap); ListenTogether.cheer(emoji) }).semantics { contentDescription = "Send $emoji" }, contentAlignment = Alignment.Center) { Text(emoji, fontSize = 23.sp) }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) = Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), Glass.Regular).padding(horizontal = 18.dp, vertical = 15.dp)) { content() }

@Composable
private fun InviteCard(code: String, onCopy: () -> Unit, onShare: () -> Unit) = Card {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Room code", style = MaterialTheme.typography.bodySmall, color = Soft)
            Text(code, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = 4.sp), color = Ink, maxLines = 1, modifier = Modifier.padding(top = 1.dp).semantics { contentDescription = code.toList().joinToString(" ") })
        }
        GlassIconButton(Icons.Rounded.ContentCopy, "Copy code", onCopy)
        Row(Modifier.padding(start = 8.dp).height(40.dp).pressable(onClick = onShare).clip(Radius.pill).background(Color.White).padding(start = 13.dp, end = 17.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Share, contentDescription = null, tint = Color.Black, modifier = Modifier.size(17.dp))
            Text("Invite", style = MaterialTheme.typography.labelLarge, color = Color.Black, modifier = Modifier.padding(start = 7.dp))
        }
    }
}

@Composable
private fun OpenSwitch(open: Boolean) = Card {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Friends can change the music", style = MaterialTheme.typography.titleSmall, color = Ink)
            Text(if (open) "They can pick and skip songs too." else "They can still add songs to the queue.", style = MaterialTheme.typography.bodySmall, color = Soft, modifier = Modifier.padding(top = 2.dp))
        }
        Switch(open, ListenTogether::setOpen, colors = SwitchDefaults.colors(checkedTrackColor = Color.White, checkedThumbColor = Color.Black, uncheckedTrackColor = Color.White.copy(alpha = 0.12f), uncheckedThumbColor = Color.White.copy(alpha = 0.8f), uncheckedBorderColor = Color.Transparent))
    }
}

/** Side by side in one room, two speakers can differ by a hair (Bluetooth adds its own delay): set by ear, once. */
@Composable
private fun EchoCard() = Card {
    val trim by MyDevices.trim.collectAsState()
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().pressable(onClick = { open = !open }), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Hear an echo?", style = MaterialTheme.typography.titleSmall, color = Ink)
            Text("Only when your speakers are side by side.", style = MaterialTheme.typography.bodySmall, color = Soft, modifier = Modifier.padding(top = 2.dp))
        }
        Text(if (open) "Done" else "Fix it", style = MaterialTheme.typography.labelLarge, color = Ink, modifier = Modifier.padding(8.dp))
    }
    AnimatedVisibility(open) {
        Column {
            Text("Move this device until the echo is gone.", style = MaterialTheme.typography.bodySmall, color = Soft, modifier = Modifier.padding(top = 12.dp))
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Step("Later") { MyDevices.setTrim(trim - 20); ListenTogether.remeasure() }
                Text(if (trim == 0L) "0 ms" else "%+d ms".format(trim), style = MaterialTheme.typography.titleSmall, color = Ink)
                Step("Earlier") { MyDevices.setTrim(trim + 20); ListenTogether.remeasure() }
            }
        }
    }
}

@Composable
private fun Step(label: String, onClick: () -> Unit) = Text(label, style = MaterialTheme.typography.labelLarge, color = Ink, modifier = Modifier.pressable(onClick = onClick).glass(Radius.pill, Glass.Frosted).padding(horizontal = 20.dp, vertical = 10.dp))

// ---------------------------------------------------------------- emojis

/** Emojis from everyone, floating up over whatever is open. */
@Composable
private fun CheerLayer() {
    val shown = remember { mutableStateListOf<Cheer>() }
    LaunchedEffect(Unit) { ListenTogether.cheers.collect { if (shown.size >= 24) shown.removeAt(0); shown += it } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = maxHeight
        shown.forEach { c -> key(c.id) { FloatingCheer(c, height, Modifier.align(Alignment.BottomCenter)) { shown.remove(c) } } }
    }
}

@Composable
private fun FloatingCheer(cheer: Cheer, height: Dp, modifier: Modifier, onGone: () -> Unit) {
    val t = remember { Animatable(0f) }
    val lane = remember { (cheer.id * 0.381966f % 1f - 0.5f) } // spread out, without two in a row on the same spot
    LaunchedEffect(Unit) { t.animateTo(1f, tween(2_600, easing = androidx.compose.animation.core.LinearOutSlowInEasing)); onGone() }
    Column(
        modifier.clearAndSetSemantics { }.graphicsLayer {
            val p = t.value
            translationX = lane * 220.dp.toPx() + kotlin.math.sin(p * 7f + lane * 9f) * 14.dp.toPx()
            translationY = -90.dp.toPx() - p * height.toPx() * 0.55f
            val grow = (p * 9f).coerceAtMost(1f)
            scaleX = 0.4f + 0.6f * grow; scaleY = scaleX
            alpha = ((1f - p) * 3f).coerceIn(0f, 1f)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(cheer.emoji, fontSize = 40.sp)
        Text(cheer.name, style = MaterialTheme.typography.labelSmall, color = Ink, modifier = Modifier.clip(Radius.pill).background(Color.Black.copy(alpha = 0.45f)).padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

// ---------------------------------------------------------------- the way in, from elsewhere

/** On Home: the room you're in, or an invitation to start one. */
@Composable
fun TogetherCard(modifier: Modifier = Modifier, room: Room? = ListenTogether.room.collectAsState().value) {
    val r = room
    val shape = RoundedCornerShape(22.dp)
    if (r == null) {
        Row(
            modifier.fillMaxWidth().pressable(onClick = TogetherFlow::show).clip(shape).background(Brush.linearGradient(listOf(Color(0xFF124E66), Color(0xFF3A3AA8)))).padding(start = 18.dp, end = 16.dp, top = 16.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Listen together", style = MaterialTheme.typography.titleMedium.copy(fontSize = 19.sp, fontWeight = FontWeight.Bold), color = Ink)
                Text("Same song, same moment", style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.8f), modifier = Modifier.padding(top = 2.dp))
            }
            Text("Start", style = MaterialTheme.typography.labelLarge, color = Color.Black, modifier = Modifier.clip(Radius.pill).background(Color.White).padding(horizontal = 18.dp, vertical = 9.dp))
        }
        return
    }
    val light = rememberArtworkLight(r.song?.let { it.cover.ifBlank { it.artworkUrl } }, DefaultLight)
    val (words, tone) = status(r)
    Row(
        modifier.fillMaxWidth().pressable(onClick = TogetherFlow::show).clip(shape).background(Color(0xFF101016)).background(Brush.linearGradient(listOf(light.key.copy(alpha = 0.55f), light.fill.copy(alpha = 0.30f)))).glass(shape, Glass.Regular).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(r.song?.artworkUrl, Modifier.size(58.dp), shape = RoundedCornerShape(14.dp))
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LiveDot(tone, beating = tone == Success, size = 7.dp)
                Text(words, style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.85f), maxLines = 1, modifier = Modifier.padding(start = 7.dp))
            }
            Text(withWhom(r), style = MaterialTheme.typography.titleMedium, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            r.song?.let { Text("${it.title} · ${it.artist}", style = MaterialTheme.typography.bodySmall, color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        PeopleStack(r.people, 34.dp, Modifier.padding(end = 4.dp), most = 2, edge = Color(0xFF24222E))
    }
}

/** Across the top of Now Playing while you're in a room: who with, and how it's going. */
@Composable
fun RoomPill(room: Room, modifier: Modifier = Modifier) {
    val tone = status(room).second
    Row(
        modifier.height(40.dp).pressable(onClick = TogetherFlow::show).glass(Radius.pill, Glass.Clear, tint = Color.Black.copy(alpha = 0.12f)).padding(start = 6.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PeopleStack(room.people, 28.dp, most = 2)
        Text(withWhom(room), style = MaterialTheme.typography.labelLarge, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).padding(horizontal = 9.dp))
        LiveDot(tone, beating = tone == Success, size = 7.dp)
    }
}

/** For a top bar: opens Listen together, and shows who's here while you're in a room. */
@Composable
fun TogetherButton(modifier: Modifier = Modifier, room: Room? = ListenTogether.room.collectAsState().value) {
    val r = room
    if (r == null) { GlassIconButton(Icons.Rounded.Groups, "Listen together", TogetherFlow::show, modifier); return }
    Row(
        modifier.height(40.dp).pressable(onClick = TogetherFlow::show).glass(Radius.pill, Glass.Regular).padding(start = 5.dp, end = 11.dp).semantics(mergeDescendants = true) { contentDescription = "Listening together, ${withWhom(r)}" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PeopleStack(r.people, 30.dp, most = 1)
        Box(Modifier.width(7.dp))
        val tone = status(r).second
        LiveDot(tone, beating = tone == Success, size = 7.dp)
    }
}
