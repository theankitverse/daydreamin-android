package com.daydreamin.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.cloud.AccountState
import com.daydreamin.app.data.cloud.CloudException
import com.daydreamin.app.ui.theme.Glass
import com.daydreamin.app.ui.theme.Radius
import com.daydreamin.app.ui.theme.glass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Opens the account card from anywhere. */
object AccountFlow {
    var open by mutableStateOf(false)
    fun show() { open = true }
}

/** One line on where the account stands, for Settings and Profile. */
fun accountLine(s: AccountState): String = when {
    s.email == null -> "Have the same likes, playlists, history and vibes on your phone and computer. Optional."
    s.syncing -> "${s.email} · Syncing…"
    s.problem != null -> "${s.email} · ${s.problem}"
    else -> "${s.email} · In sync"
}

private enum class Step { SIGN_IN, SIGN_UP, FORGOT, DELETE }

@Composable
fun AccountHost() {
    if (!AccountFlow.open) return
    val state by Account.state.collectAsState()
    Dialog(onDismissRequest = { AccountFlow.open = false }) {
        Column(
            Modifier.widthIn(max = 440.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color(0xFF141418)).glass(RoundedCornerShape(24.dp), Glass.Regular)
                .verticalScroll(rememberScrollState()).padding(22.dp),
        ) { AccountCard(state) }
    }
}

@Composable
private fun AccountCard(state: AccountState) {
    val signedIn = state.email != null
    var step by remember(signedIn) { mutableStateOf(Step.SIGN_IN) }
    var email by remember { mutableStateOf("") }
    var password by remember(signedIn, step == Step.DELETE, step == Step.FORGOT) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var said by remember(step) { mutableStateOf<String?>(null) }
    val close = { AccountFlow.open = false }
    val google = com.daydreamin.app.platform.rememberGoogleSignIn()
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var inBrowser by remember { mutableStateOf(false) }

    // Runs on the app's own scope: closing the card mustn't leave an account half made or half deleted.
    fun run(work: suspend () -> Unit) {
        if (busy) return
        busy = true; said = null
        job = AppGraph.appScope.launch {
            try { work() }
            catch (e: CancellationException) { throw e }
            catch (e: CloudException) { said = e.message }
            catch (e: java.io.IOException) { said = "No connection. Check your internet and try again." }
            catch (e: Exception) { said = "That didn't work. Try again in a bit." }
            finally { busy = false; inBrowser = false }
        }
    }
    // Google first, then [then] with what it handed over. (On a computer that's in the browser, so it can be called off.)
    fun withGoogle(then: suspend (String) -> Unit) {
        val g = google ?: return
        run {
            inBrowser = com.daydreamin.app.platform.isDesktop
            val token = try { g.idToken() } finally { inBrowser = false }
            if (token != null) then(token)
        }
    }
    if (inBrowser) {
        Heading("Finish in your browser", "Choose your Google account there, then come back. This closes by itself.")
        Buttons { Quiet("Cancel") { job?.cancel() } }
        return
    }

    if (signedIn && step != Step.DELETE) {
        Heading("Your account", state.email.orEmpty())
        Note(
            when {
                state.syncing -> "Syncing…"
                state.problem != null -> state.problem
                else -> "Your likes, playlists, history and vibes are in sync."
            },
        )
        Note("Sign in to the same account on your other devices and they'll match. Downloads and settings stay on each device.")
        Buttons {
            Quiet("Sign out") { run { Account.signOut(); Toaster.show("Signed out. Your library is still here.") } }
            Main("Sync now", busy || state.syncing) { Account.syncSoon() }
        }
        Text("Delete my account", style = MaterialTheme.typography.labelLarge, color = Color(0xFFFF8A80), modifier = Modifier.pressable(onClick = { step = Step.DELETE }).padding(vertical = 10.dp))
        return
    }

    when (step) {
        Step.SIGN_IN, Step.SIGN_UP -> {
            val new = step == Step.SIGN_UP
            Heading(if (new) "Create an account" else "Sign in", "The same likes, playlists, history and vibes on every device. The app works fine without it.")
            if (google != null) {
                GoogleButton(busy) { withGoogle { Account.signInWithGoogle(it); close(); Toaster.show("Signed in. Syncing your library.") } }
                Text("or use your email", style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.5f), modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
            val go = { run { if (new) Account.signUp(email, password) else Account.signIn(email, password); close(); Toaster.show("Signed in. Syncing your library.") } }
            Field(email, { email = it }, "Email", ImeAction.Next)
            Spacer(Modifier.height(10.dp))
            Field(password, { password = it }, if (new) "Password (6 characters or more)" else "Password", ImeAction.Go, secret = true, onGo = go)
            said?.let { Note(it) }
            if (!new) Text("Forgot password?", style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = 0.7f), modifier = Modifier.pressable(onClick = { step = Step.FORGOT }).padding(vertical = 12.dp))
            Buttons {
                Quiet(if (new) "I have an account" else "Create account") { step = if (new) Step.SIGN_IN else Step.SIGN_UP }
                Main(if (new) "Create" else "Sign in", busy, go)
            }
        }
        Step.FORGOT -> {
            Heading("Reset password", "We'll email you a link to choose a new one.")
            val go = { run { Account.sendPasswordReset(email); said = "If there's an account with that email, a link is on its way. Check spam too." } }
            Field(email, { email = it }, "Email", ImeAction.Go, onGo = go)
            said?.let { Note(it) }
            Buttons { Quiet("Back") { step = Step.SIGN_IN }; Main("Send link", busy, go) }
        }
        Step.DELETE -> if (state.google && google != null) {
            Heading("Delete your account?", "The account and everything stored with it are deleted for good. The library on this device stays. Choose your Google account again to confirm.")
            said?.let { Note(it) }
            Buttons { Quiet("Cancel") { step = Step.SIGN_IN }; Main("Delete", busy, { withGoogle { Account.deleteWithGoogle(it); close(); Toaster.show("Your account is deleted") } }, danger = true) }
        } else {
            Heading("Delete your account?", "The account and everything stored with it are deleted for good. The library on this device stays. ${if (google != null) "Enter your password to confirm, or use Google if you've signed in with it." else "Enter your password to confirm."}")
            val go = { run { Account.delete(password); close(); Toaster.show("Your account is deleted") } }
            Field(password, { password = it }, "Password", ImeAction.Go, secret = true, onGo = go)
            said?.let { Note(it) }
            Buttons {
                Quiet("Cancel") { step = Step.SIGN_IN }
                if (google != null) Quiet("Use Google") { withGoogle { Account.deleteWithGoogle(it); close(); Toaster.show("Your account is deleted") } }
                Main("Delete", busy, go, danger = true)
            }
        }
    }
}

/** Google's button, by its rules for the dark one: its own G, its own words. */
@Composable
private fun GoogleButton(busy: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(50.dp).pressable(onClick = { if (!busy) onClick() }).clip(Radius.pill).background(Color.White),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.foundation.Image(GoogleG, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text("Continue with Google", style = MaterialTheme.typography.titleMedium, color = Color(0xFF1F1F1F))
    }
}

private val GoogleG: androidx.compose.ui.graphics.vector.ImageVector by lazy {
    androidx.compose.ui.graphics.vector.ImageVector.Builder("Google", 24.dp, 24.dp, 24f, 24f).apply {
        listOf(
            0xFF4285F4 to "M22.56 12.25c0-.78-.07-1.53-.2-2.25H12v4.26h5.92c-.26 1.37-1.04 2.53-2.21 3.31v2.77h3.57c2.08-1.92 3.28-4.74 3.28-8.09z",
            0xFF34A853 to "M12 23c2.97 0 5.46-.98 7.28-2.66l-3.57-2.77c-.98.66-2.23 1.06-3.71 1.06-2.86 0-5.29-1.93-6.16-4.53H2.18v2.84C3.99 20.53 7.7 23 12 23z",
            0xFFFBBC05 to "M5.84 14.09c-.22-.66-.35-1.36-.35-2.09s.13-1.43.35-2.09V7.07H2.18C1.43 8.55 1 10.22 1 12s.43 3.45 1.18 4.93l2.85-2.22.81-.62z",
            0xFFEA4335 to "M12 5.38c1.62 0 3.06.56 4.21 1.64l3.15-3.15C17.45 2.09 14.97 1 12 1 7.7 1 3.99 3.47 2.18 7.07l3.66 2.84c.87-2.6 3.3-4.53 6.16-4.53z",
        ).forEach { (color, path) -> addPath(androidx.compose.ui.graphics.vector.addPathNodes(path), fill = SolidColor(Color(color))) }
    }.build()
}

@Composable
internal fun Heading(title: String, body: String) {
    Text(title, style = MaterialTheme.typography.titleLarge, color = Color.White)
    Text(body, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.65f), modifier = Modifier.padding(top = 6.dp, bottom = 16.dp))
}

@Composable
internal fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.85f), modifier = Modifier.padding(vertical = 8.dp))

@Composable
internal fun Buttons(content: @Composable () -> Unit) =
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) { content() }

@Composable
internal fun Quiet(label: String, onClick: () -> Unit) =
    Text(label, style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = 0.75f), modifier = Modifier.pressable(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp))

@Composable
internal fun Main(label: String, busy: Boolean, onClick: () -> Unit, danger: Boolean = false) {
    Box(
        Modifier.pressable(onClick = { if (!busy) onClick() }).clip(Radius.pill).background(if (danger) Color(0xFFFF453A) else Color.White).padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        val ink = if (danger) Color.White else Color.Black
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (busy) Color.Transparent else ink)
        if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = ink, strokeWidth = 2.dp)
    }
}

@Composable
internal fun Main(label: String, busy: Boolean, onClick: () -> Unit) = Main(label, busy, onClick, danger = false)

@Composable
internal fun Field(value: String, onChange: (String) -> Unit, hint: String, ime: ImeAction, secret: Boolean = false, onGo: () -> Unit = {}) {
    val focus = LocalFocusManager.current
    var shown by remember { mutableStateOf(false) }
    BasicTextField(
        value = value,
        onValueChange = { onChange(it.take(200)) },
        singleLine = true,
        textStyle = MaterialTheme.typography.titleMedium.copy(color = Color.White),
        cursorBrush = SolidColor(Color.White),
        visualTransformation = if (secret && !shown) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (secret) KeyboardType.Password else KeyboardType.Email, imeAction = ime),
        keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Down) }, onGo = { onGo() }),
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Row(Modifier.fillMaxWidth().height(52.dp).glass(Radius.pill, Glass.Clear).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(hint, style = MaterialTheme.typography.titleMedium, color = Color.White.copy(alpha = 0.4f), maxLines = 1)
                    inner()
                }
                if (secret) Icon(
                    if (shown) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, contentDescription = if (shown) "Hide password" else "Show password",
                    tint = Color.White.copy(alpha = 0.6f), modifier = Modifier.pressable(onClick = { shown = !shown }).padding(6.dp).size(20.dp),
                )
            }
        },
    )
}
