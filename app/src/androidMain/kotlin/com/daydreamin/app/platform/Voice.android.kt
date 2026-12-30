package com.daydreamin.app.platform

import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext

/** The phone's own speech screen does the listening, so the app never needs the microphone. */
@Composable
actual fun rememberVoiceInput(prompt: String, onHeard: (String) -> Unit): (() -> Unit)? {
    val context = LocalContext.current
    val heard by rememberUpdatedState(onHeard)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { heard(it) }
    }
    val ask = remember(prompt) {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
    }
    val available = remember { ask.resolveActivity(context.packageManager) != null }
    return if (available) ({ runCatching { launcher.launch(ask) } }) else null
}
