package com.daydreamin.app.data.cloud

import com.daydreamin.app.data.remote.LegacyTls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Daydreamin's Firebase project. None of this is secret (every Firebase app ships it): what keeps
 * people's libraries private is the project's rules, which let each account reach only its own data.
 */
object CloudConfig {
    const val API_KEY = "AIzaSyD6UEaUOMzUHC1dtYWEbNPTVTrQTULIWjg"
    const val PROJECT = "daydreamin-354d0"
    /** Who Google is asked to sign you in to, on Android. */
    const val GOOGLE_WEB_CLIENT = "640413405803-etib3qahbjhj67jvrp5dpqhe5aahoevr.apps.googleusercontent.com"
    /** For development: a stand-in on this machine, set before anything signs in. */
    var testServer: String? = null
    val ROOMS: String get() = testServer ?: "https://daydreamin-354d0-default-rtdb.asia-southeast1.firebasedatabase.app"
}

/** Something the cloud said no to. [code] is Firebase's own word for it; the message is fit to show. */
class CloudException(val code: String, message: String) : IOException(message)

data class Session(val uid: String, val email: String, val refreshToken: String, val idToken: String, val expiresAtMs: Long)

/** One stored piece of a library. [data] is null when it was deleted. */
class CloudDoc(val name: String, val data: ByteArray?, val updateTime: String)
class CloudWrite(val name: String, val data: ByteArray?, /** The version this replaces; null for a new one. */ val replaces: String?)

/** Firebase over plain HTTPS: the same code on the phone and the desktop, which Firebase has no library for. */
class CloudApi(
    private val authUrl: String = CloudConfig.testServer ?: "https://identitytoolkit.googleapis.com/v1",
    private val tokenUrl: String = CloudConfig.testServer?.plus("/token") ?: "https://securetoken.googleapis.com/v1/token",
    private val storeUrl: String = CloudConfig.testServer ?: "https://firestore.googleapis.com/v1",
    private val http: OkHttpClient = with(LegacyTls) { OkHttpClient.Builder().withLegacyRoots() }.connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build(),
) {
    private val database = "projects/${CloudConfig.PROJECT}/databases/(default)"
    private fun parent(uid: String) = "$database/documents/users/$uid"

    // ---- accounts

    suspend fun signUp(email: String, password: String) = account("signUp", email, password)
    suspend fun signIn(email: String, password: String) = account("signInWithPassword", email, password)

    /** With what Google's own sign-in handed over. The first time makes the account; an address already here opens the same one. */
    suspend fun signInWithGoogle(googleToken: String): Session {
        val r = post("$authUrl/accounts:signInWithIdp?key=${CloudConfig.API_KEY}", buildJsonObject {
            put("postBody", "id_token=$googleToken&providerId=google.com"); put("requestUri", "http://localhost"); put("returnSecureToken", true)
        }).jsonObject
        if (r.text("idToken").isEmpty()) throw CloudException("NEEDS_PASSWORD", "There's already an account with that email. Sign in with its password instead.")
        return Session(r.text("localId"), r.text("email"), r.text("refreshToken"), r.text("idToken"), expiry(r.text("expiresIn")))
    }

    private suspend fun account(what: String, email: String, password: String): Session {
        val r = post("$authUrl/accounts:$what?key=${CloudConfig.API_KEY}", buildJsonObject { put("email", email.trim()); put("password", password); put("returnSecureToken", true) }).jsonObject
        return Session(r.text("localId"), r.text("email"), r.text("refreshToken"), r.text("idToken"), expiry(r.text("expiresIn")))
    }

    suspend fun sendPasswordReset(email: String) { post("$authUrl/accounts:sendOobCode?key=${CloudConfig.API_KEY}", buildJsonObject { put("requestType", "PASSWORD_RESET"); put("email", email.trim()) }) }
    suspend fun deleteAccount(session: Session) { post("$authUrl/accounts:delete?key=${CloudConfig.API_KEY}", buildJsonObject { put("idToken", session.idToken) }) }

    suspend fun refresh(session: Session): Session {
        val r = post("$tokenUrl?key=${CloudConfig.API_KEY}", buildJsonObject { put("grant_type", "refresh_token"); put("refresh_token", session.refreshToken) }).jsonObject
        return session.copy(refreshToken = r.text("refresh_token"), idToken = r.text("id_token"), expiresAtMs = expiry(r.text("expires_in")))
    }

    private fun expiry(seconds: String) = System.currentTimeMillis() + ((seconds.toLongOrNull() ?: 3600) - 300) * 1000

    // ---- the library

    /** Pieces changed after [since] (an RFC 3339 time; null for all of them), oldest first. */
    suspend fun changed(session: Session, since: String?): List<CloudDoc> {
        val query = buildJsonObject {
            putJsonObject("structuredQuery") {
                putJsonArray("from") { add(buildJsonObject { put("collectionId", "library") }) }
                if (since != null) putJsonObject("where") {
                    putJsonObject("fieldFilter") {
                        putJsonObject("field") { put("fieldPath", "at") }
                        put("op", "GREATER_THAN")
                        putJsonObject("value") { put("timestampValue", since) }
                    }
                }
                putJsonArray("orderBy") { add(buildJsonObject { putJsonObject("field") { put("fieldPath", "at") } }) }
            }
        }
        return post("$storeUrl/${parent(session.uid)}:runQuery", query, session).jsonArray.mapNotNull { row ->
            val doc = row.jsonObject["document"]?.jsonObject ?: return@mapNotNull null
            val fields = doc["fields"]?.jsonObject
            val data = fields?.get("data")?.jsonObject?.get("bytesValue")?.jsonPrimitive?.contentOrNull
            CloudDoc(doc.text("name").substringAfterLast('/'), data?.let(::fromBase64), doc.text("updateTime"))
        }
    }

    /** All of [writes] or none. Returns each one's new version. Throws FAILED_PRECONDITION / ALREADY_EXISTS when another device got there first. */
    suspend fun commit(session: Session, writes: List<CloudWrite>): List<String> {
        val body = buildJsonObject {
            putJsonArray("writes") {
                writes.forEach { w ->
                    add(buildJsonObject {
                        putJsonObject("update") {
                            put("name", "${parent(session.uid)}/library/${w.name}")
                            putJsonObject("fields") {
                                if (w.data == null) putJsonObject("gone") { put("booleanValue", true) }
                                else putJsonObject("data") { put("bytesValue", toBase64(w.data)) }
                            }
                        }
                        putJsonArray("updateTransforms") { add(buildJsonObject { put("fieldPath", "at"); put("setToServerValue", "REQUEST_TIME") }) }
                        putJsonObject("currentDocument") { if (w.replaces == null) put("exists", false) else put("updateTime", w.replaces) }
                    })
                }
            }
        }
        val r = post("$storeUrl/$database/documents:commit", body, session).jsonObject
        return r["writeResults"]!!.jsonArray.map { it.jsonObject["updateTime"]?.jsonPrimitive?.contentOrNull ?: r.text("commitTime") }
    }

    /** Every piece, gone for good (deleting the account). */
    suspend fun wipe(session: Session, names: List<String>) = names.chunked(200).forEach { some ->
        post("$storeUrl/$database/documents:commit", buildJsonObject {
            putJsonArray("writes") { some.forEach { n -> add(buildJsonObject { put("delete", "${parent(session.uid)}/library/$n") }) } }
        }, session)
    }

    private suspend fun post(url: String, body: JsonObject, session: Session? = null): JsonElement = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(JSON))
            .apply { if (session != null) header("Authorization", "Bearer ${session.idToken}") }.build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            if (!response.isSuccessful) {
                val error = ((parsed as? JsonObject) ?: (parsed as? JsonArray)?.firstOrNull() as? JsonObject)?.get("error")
                throw explained((error as? JsonObject), response.code)
            }
            parsed ?: JsonNull
        }
    }

    private fun explained(error: JsonObject?, http: Int): CloudException {
        val said = error?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty()
        val status = error?.get("status")?.jsonPrimitive?.contentOrNull.orEmpty()
        // ("WEAK_PASSWORD : Password should be at least 6 characters")
        val code = said.substringBefore(' ').takeIf { c -> c.length > 3 && c.all { it.isUpperCase() || it == '_' || it.isDigit() } } ?: status.ifEmpty { "HTTP_$http" }
        return CloudException(code, when (code) {
            "EMAIL_EXISTS" -> "There's already an account with that email. Sign in instead."
            "INVALID_LOGIN_CREDENTIALS", "EMAIL_NOT_FOUND", "INVALID_PASSWORD" -> "That email and password don't match an account. If you've used Google with this email, choose Continue with Google."
            "INVALID_EMAIL", "MISSING_EMAIL" -> "That doesn't look like an email address."
            "WEAK_PASSWORD", "MISSING_PASSWORD", "PASSWORD_DOES_NOT_MEET_REQUIREMENTS" -> "Choose a password of at least 6 characters."
            "TOO_MANY_ATTEMPTS_TRY_LATER" -> "Too many tries. Wait a few minutes and try again."
            "USER_DISABLED" -> "This account has been turned off."
            "TOKEN_EXPIRED", "INVALID_REFRESH_TOKEN", "USER_NOT_FOUND", "INVALID_ID_TOKEN" -> "Please sign in again."
            "INVALID_IDP_RESPONSE", "OPERATION_NOT_ALLOWED" -> "Google sign-in isn't working right now. Use your email instead."
            "RESOURCE_EXHAUSTED", "QUOTA_EXCEEDED" -> "Sync is over its limit for today. It'll carry on by itself later."
            else -> "The cloud couldn't be reached. Try again in a bit."
        })
    }

    private fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.contentOrNull.orEmpty()

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class) internal fun toBase64(b: ByteArray) = kotlin.io.encoding.Base64.Default.encode(b)
        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class) internal fun fromBase64(s: String) = kotlin.io.encoding.Base64.Default.decode(s)
    }
}
