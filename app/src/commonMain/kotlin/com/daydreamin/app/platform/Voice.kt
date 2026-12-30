package com.daydreamin.app.platform

import androidx.compose.runtime.Composable

/**
 * Listens, and hands over what was said. Null where the system has nothing to listen with, so the
 * button isn't there. (A computer has its own dictation, which types into any box.)
 */
@Composable
expect fun rememberVoiceInput(prompt: String, onHeard: (String) -> Unit): (() -> Unit)?
