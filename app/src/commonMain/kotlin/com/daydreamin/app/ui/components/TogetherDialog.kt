package com.daydreamin.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.cloud.CloudException
import com.daydreamin.app.data.together.ListenTogether
import com.daydreamin.app.data.together.Room
import com.daydreamin.app.ui.theme.Glass
import com.daydreamin.app.ui.theme.glass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Opens the listen-together card from anywhere. */
object TogetherFlow {
    var open by mutableStateOf(false)
    fun show() { open = true }
}

/** What the menu entry says: what it is, or the room you're in. */
@Composable
fun togetherLabel(): String {
    val room by ListenTogether.room.collectAsState()
    return room?.let { "Listening together · ${it.code}" } ?: "Listen together"
}

@Composable
fun TogetherHost() {
    if (!TogetherFlow.open) return
    val room by ListenTogether.room.collectAsState()
    val account by Account.state.collectAsState()
    Dialog(onDismissRequest = { TogetherFlow.open = false }) {
        Column(
            Modifier.widthIn(max = 440.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color(0xFF141418)).glass(RoundedCornerShape(24.dp), Glass.Regular)
                .verticalScroll(rememberScrollState()).padding(22.dp),
        ) {
            val now = room
            when {
                account.email == null -> {
                    Heading("Listen together", "Play the same song at the same moment with friends, wherever they are. Everyone needs a free Daydreamin account.")
                    Buttons { Quiet("Not now") { TogetherFlow.open = false }; Main("Sign in", false, { TogetherFlow.open = false; AccountFlow.show() }) }
                }
                now == null -> Enter()
                else -> InRoom(now)
            }
        }
    }
}

@Composable
private fun Enter() {
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<String?>(null) }
    fun run(work: suspend () -> Unit) {
        if (busy) return
        busy = true; said = null
        AppGraph.appScope.launch {
            try { work() } catch (e: CancellationException) { throw e } catch (e: CloudException) { said = e.message }
            catch (e: Exception) { said = "Couldn't connect. Check your internet and try again." } finally { busy = false }
        }
    }
    Heading("Listen together", "Start a room and share its code, or join a friend's. The host picks the music, and anyone can add songs.")
    Field(code, { code = ListenTogether.cleanCode(it) }, "Room code", ImeAction.Go, onGo = { run { ListenTogether.join(code) } })
    said?.let { Note(it) }
    Buttons {
        Quiet("Start a room") { run { ListenTogether.start() } }
        Main("Join", busy, { run { ListenTogether.join(code) } })
    }
}

@Composable
private fun InRoom(room: Room) {
    val clipboard = LocalClipboardManager.current
    Heading(if (room.hosting) "Your room" else "${room.hostName}'s room", if (room.hosting) "Friends open Listen together in Daydreamin and type this code. They hear what you play." else "You hear what ${room.hostName} plays. Songs you add to the queue play next, for everyone.")
    Text(room.code, style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Black, letterSpacing = 6.sp), color = Color.White)
    Spacer(Modifier.height(12.dp))
    if (!room.connected) Note("Reconnecting…")
    if (!room.hosting) room.song?.let { Note("Playing ${it.title}") }
    if (!room.following) Note("You paused or picked something else, so you're listening on your own.")
    if (room.people.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Here: ${room.people.joinToString(", ")}", style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.7f), maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
    Buttons {
        Quiet(if (room.hosting) "End room" else "Leave") { TogetherFlow.open = false; AppGraph.appScope.launch { ListenTogether.leave() } }
        if (!room.following) Main("Catch up", false, { ListenTogether.catchUp() })
        else Main("Copy code", false, { clipboard.setText(AnnotatedString(room.code)); Toaster.show("Code copied") })
    }
}
