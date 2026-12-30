package com.daydreamin.app.platform

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.daydreamin.app.data.cloud.CloudConfig
import com.daydreamin.app.data.cloud.CloudException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The phone's own account picker (Google Play services). */
@Composable
actual fun rememberGoogleSignIn(): GoogleSignIn? {
    val context = LocalContext.current
    return remember(context) {
        GoogleSignIn {
            val activity = context.activity() ?: return@GoogleSignIn null
            val ask = GetCredentialRequest.Builder().addCredentialOption(GetSignInWithGoogleOption.Builder(CloudConfig.GOOGLE_WEB_CLIENT).build()).build()
            try {
                val got = withContext(Dispatchers.Main) { CredentialManager.create(activity).getCredential(activity, ask) }.credential
                if (got !is CustomCredential) throw CloudException("GOOGLE", "Google sign-in didn't work. Use your email instead.")
                GoogleIdTokenCredential.createFrom(got.data).idToken
            } catch (e: GetCredentialCancellationException) {
                Log.d("Google", "backed out: ${e.message}")
                null
            } catch (e: NoCredentialException) {
                Log.w("Google", "none", e)
                throw CloudException("GOOGLE", "There's no Google account on this phone that can be used. Use your email instead.")
            } catch (e: GetCredentialException) {
                Log.w("Google", e.type, e)
                throw CloudException("GOOGLE", "Google sign-in isn't working on this phone. Use your email instead.")
            }
        }
    }
}

private fun Context.activity(): Activity? = generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
