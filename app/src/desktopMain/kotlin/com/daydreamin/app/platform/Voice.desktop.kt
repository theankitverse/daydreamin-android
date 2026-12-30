package com.daydreamin.app.platform

import androidx.compose.runtime.Composable

@Composable
actual fun rememberVoiceInput(prompt: String, onHeard: (String) -> Unit): (() -> Unit)? = null
