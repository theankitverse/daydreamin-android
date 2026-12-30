package com.daydreamin.app.platform

import com.daydreamin.app.AppInfo
import com.daydreamin.app.data.cloud.Account
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserSignInTest {
    private fun params(q: String) = q.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
    private fun visit(url: String) = (URI(url).toURL().openConnection() as HttpURLConnection).responseCode

    @Test fun theBrowserHandsBackACode() = runBlocking {
        AppInfo.googleClient = "client"; AppInfo.googleSecret = "not-a-real-one"
        var sent: Map<String, String> = emptyMap(); var asked: Map<String, String> = emptyMap(); val codes = ArrayList<Int>()
        val google = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/token") { x -> sent = params(x.requestBody.reader().readText()); val b = "{\"id_token\":\"tok\"}".toByteArray(); x.sendResponseHeaders(200, b.size.toLong()); x.responseBody.use { it.write(b) } }
            start()
        }
        val browser = { url: String ->
            asked = params(url.substringAfter('?')); val back = asked["redirect_uri"]!!
            thread { codes += visit("$back/favicon.ico"); codes += visit("$back/?code=evil&state=guess"); codes += visit("$back/?state=${asked["state"]}&code=good%2Fone") }
            Unit
        }
        assertEquals("tok", BrowserSignIn(browser, "http://x/auth", "http://127.0.0.1:${google.address.port}/token").idToken())
        google.stop(0)
        assertEquals(listOf(404, 404), codes.take(2))
        assertEquals("good/one", sent["code"]); assertEquals(asked["redirect_uri"], sent["redirect_uri"])
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(sent["code_verifier"]!!.toByteArray()))
        assertEquals(asked["code_challenge"], challenge); assertTrue("not-a-real-one" !in asked.toString())
    }

    @Test fun sayingNoOrGivingUp() = runBlocking {
        val no = { url: String -> val q = params(url.substringAfter('?')); thread { visit("${q["redirect_uri"]}/?error=access_denied&state=${q["state"]}") }; Unit }
        assertNull(BrowserSignIn(no, "http://x/auth", "http://127.0.0.1:1/").idToken())
        var port = 0
        val waiting = launch { BrowserSignIn({ port = URI(params(it.substringAfter('?'))["redirect_uri"]!!).port }, "http://x/auth", "http://x").idToken() }
        while (port == 0) delay(20)
        waiting.cancelAndJoin()
        assertNotNull(runCatching { visit("http://127.0.0.1:$port/") }.exceptionOrNull(), "the port is still open")
        Unit
    }

    @Test fun whoATokenIsFor() {
        val t = "h." + Base64.getUrlEncoder().withoutPadding().encodeToString("{\"email\":\"me@example.com\"}".toByteArray()) + ".s"
        assertEquals("me@example.com", Account.emailIn(t)); assertNull(Account.emailIn("junk"))
    }
}
