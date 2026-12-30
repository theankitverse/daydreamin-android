package com.daydreamin.app.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.daydreamin.app.AppInfo
import com.daydreamin.app.data.cloud.CloudConfig
import com.daydreamin.app.data.cloud.CloudException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

@Composable
actual fun rememberGoogleSignIn(): GoogleSignIn? = remember { if (BrowserSignIn.available) GoogleSignIn { BrowserSignIn().idToken() } else null }

/**
 * Google's way for computer programs: you sign in in your own browser, which then hands a one-time
 * code to a port that's open only on this computer and only while you do. The app never sees your password.
 */
internal class BrowserSignIn(
    private val open: (String) -> Unit = { openUrl(it, "Couldn't open your browser") },
    private val authUrl: String = CloudConfig.testServer?.plus("/google/auth") ?: "https://accounts.google.com/o/oauth2/v2/auth",
    private val tokenUrl: String = CloudConfig.testServer?.plus("/google/token") ?: "https://oauth2.googleapis.com/token",
    private val waitMs: Long = 5 * 60_000L,
) {
    suspend fun idToken(): String? {
        val verifier = random(); val state = random()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { door ->
            val back = "http://127.0.0.1:${door.localPort}"
            fun q(s: String) = URLEncoder.encode(s, "UTF-8")
            val challenge = url64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
            withContext(Dispatchers.IO) {
                open("$authUrl?response_type=code&client_id=${q(AppInfo.googleClient)}&redirect_uri=${q(back)}&scope=${q("openid email")}&state=$state&code_challenge=$challenge&code_challenge_method=S256&prompt=select_account")
            }
            // (Interrupting a waiting socket does nothing, so it wakes now and then to see if you gave up.)
            val code = runInterruptible(Dispatchers.IO) { waitForCode(door, state) } ?: return null
            return withContext(Dispatchers.IO) { exchange(code, verifier, back) }
        }
    }

    private fun waitForCode(door: ServerSocket, state: String): String? {
        door.soTimeout = 500
        val until = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < until) {
            if (Thread.interrupted()) throw InterruptedException()
            val visit = try { door.accept() } catch (e: SocketTimeoutException) { continue }
            val answer = runCatching {
                visit.use { s ->
                    s.soTimeout = 3_000
                    val asked = s.getInputStream().bufferedReader().readLine().orEmpty().split(' ').getOrElse(1) { "" }
                    val said = asked.substringAfter('?', "").split('&').filter { '=' in it }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
                    // Anything that isn't Google answering this very request (a favicon, another program) is turned away.
                    val ours = said["state"] == state && ("code" in said || "error" in said)
                    val page = if (!ours) "" else page(if ("code" in said) "You're signed in" else "Sign-in cancelled", "You can close this tab and go back to Daydreamin.")
                    s.getOutputStream().write("HTTP/1.1 ${if (ours) "200 OK" else "404 Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${page.toByteArray().size}\r\nConnection: close\r\n\r\n$page".toByteArray())
                    s.getOutputStream().flush()
                    if (ours) Answer(said["code"]) else null
                }
            }.getOrNull() ?: continue
            return answer.code
        }
        throw CloudException("GOOGLE", "That took too long. Try again.")
    }
    private class Answer(val code: String?)

    private fun exchange(code: String, verifier: String, back: String): String {
        val form = FormBody.Builder().add("grant_type", "authorization_code").add("code", code).add("client_id", AppInfo.googleClient)
            .add("client_secret", AppInfo.googleSecret).add("redirect_uri", back).add("code_verifier", verifier).build()
        OkHttpClient().newCall(Request.Builder().url(tokenUrl).post(form).build()).execute().use { r ->
            val o = runCatching { Json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }.getOrNull()
            o?.get("id_token")?.jsonPrimitive?.contentOrNull?.let { return it }
            Log.w("Google", "no token: ${r.code} ${o?.get("error")}")
            throw CloudException("GOOGLE", "Google sign-in didn't work. Try again, or use your email.")
        }
    }

    private fun page(title: String, body: String) = "<!doctype html><meta charset=utf-8><title>Daydreamin</title><style>body{background:#0b0b10;color:#fff;font:17px system-ui;display:grid;place-items:center;height:90vh;text-align:center}p{opacity:.65}</style><div><h1>$title</h1><p>$body</p></div>"
    private fun random() = url64(ByteArray(32).also { SecureRandom().nextBytes(it) })
    private fun url64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    companion object {
        val available: Boolean get() = AppInfo.googleClient.isNotBlank() && AppInfo.googleSecret.isNotBlank()
    }
}
