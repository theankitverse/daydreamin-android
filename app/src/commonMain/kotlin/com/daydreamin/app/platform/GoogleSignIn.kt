package com.daydreamin.app.platform

import androidx.compose.runtime.Composable

/** Google's own sign-in for this device. */
fun interface GoogleSignIn {
    /** Google's proof of who you are, for Firebase; null when you backed out. Throws a CloudException fit to show. */
    suspend fun idToken(): String?
}

/** Null in a build that isn't set up for it, so the button isn't there. */
@Composable
expect fun rememberGoogleSignIn(): GoogleSignIn?
