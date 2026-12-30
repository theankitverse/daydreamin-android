package com.daydreamin.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.devices.Device
import com.daydreamin.app.data.devices.MyDevices
import com.daydreamin.app.ui.theme.Glass
import com.daydreamin.app.ui.theme.glass

/** Opens the card with your devices from anywhere. */
object DevicesFlow {
    var open by mutableStateOf(false)
    fun show() { open = true }
}

/** What the menu entry says. */
@Composable
fun devicesLabel(): String {
    val s by MyDevices.state.collectAsState()
    return if (s.linked) "Playing on ${s.playingOn} devices" else "Your devices"
}

@Composable
fun DevicesHost() {
    if (!DevicesFlow.open) return
    DisposableEffect(Unit) { MyDevices.watching.value = true; onDispose { MyDevices.watching.value = false } }
    val state by MyDevices.state.collectAsState()
    val account by Account.state.collectAsState()
    val trim by MyDevices.trim.collectAsState()
    Dialog(onDismissRequest = { DevicesFlow.open = false }) {
        Column(
            Modifier.widthIn(max = 440.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color(0xFF141418)).glass(RoundedCornerShape(24.dp), Glass.Regular)
                .verticalScroll(rememberScrollState()).padding(22.dp),
        ) {
            if (account.email == null) {
                Heading("Your devices", "Play the same music on your phone and computer at the same time. Sign in with the same account on each.")
                Buttons { Quiet("Not now") { DevicesFlow.open = false }; Main("Sign in", false, { DevicesFlow.open = false; AccountFlow.show() }) }
                return@Column
            }
            Heading("Your devices", if (state.linked) "Pause, skip or pick a song on any of them and the rest follow." else "Switch on a device to play the same music there at the same time.")
            state.devices.forEach { DeviceRow(it, together = state.linked && it.on, switch = !it.me || state.linked || state.others.any { d -> d.playing != null || d.on }) }
            if (state.others.isEmpty()) Note(state.problem ?: "Open Daydreamin on your other phone or computer, signed in as ${account.email}. It shows up here by itself.")
            if (state.linked && !state.leading) {
                Text("Hear an echo? Move this device until it's gone.", style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.65f), modifier = Modifier.padding(top = 14.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Quiet("Later") { MyDevices.setTrim(trim - 30) }
                    Text(if (trim == 0L) "0 ms" else "%+d ms".format(trim), style = MaterialTheme.typography.labelLarge, color = Color.White)
                    Quiet("Earlier") { MyDevices.setTrim(trim + 30) }
                }
            }
            Buttons { Main("Done", false, { DevicesFlow.open = false }) }
        }
    }
}

@Composable
private fun DeviceRow(d: Device, together: Boolean, switch: Boolean) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (d.phone) Icons.Rounded.Smartphone else Icons.Rounded.Computer, contentDescription = null, tint = Color.White.copy(alpha = if (d.on) 1f else 0.7f), modifier = Modifier.size(24.dp))
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(d.name, style = MaterialTheme.typography.titleMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // (What each plays is only heard now and then: together, it's the same for all.)
            val doing = if (together) "Connected" else d.playing?.let { "Playing $it" } ?: if (d.me) null else "Ready"
            Text(listOfNotNull(if (d.me) "This device" else null, doing).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (switch) Switch(d.on, { MyDevices.toggle(d.id) }, colors = SwitchDefaults.colors(checkedTrackColor = Color.White, checkedThumbColor = Color.Black, uncheckedTrackColor = Color.White.copy(alpha = 0.12f), uncheckedThumbColor = Color.White.copy(alpha = 0.7f), uncheckedBorderColor = Color.Transparent))
    }
}
