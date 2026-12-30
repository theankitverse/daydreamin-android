package com.daydreamin.app.data.together

import com.daydreamin.app.data.cloud.CloudConfig
import com.daydreamin.app.data.cloud.CloudException
import com.daydreamin.app.data.remote.LegacyTls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Listening rooms, kept in Firebase's Realtime Database over plain HTTPS (its changes arrive as an event stream). */
class RoomApi(private val base: String = CloudConfig.ROOMS, private val token: suspend () -> String) {
    private val http = with(LegacyTls) { OkHttpClient.Builder().withLegacyRoots() }.connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    // (The server says it's still there every 30 seconds.)
    private val streaming = http.newBuilder().readTimeout(75, TimeUnit.SECONDS).build()

    private suspend fun url(path: String) = "$base/$path.json?auth=${token()}"

    suspend fun get(path: String): JsonElement = call(Request.Builder().url(url(path)).get().build())
    suspend fun put(path: String, body: JsonElement): JsonElement = call(Request.Builder().url(url(path)).put(body.toString().toRequestBody(JSON)).build())
    suspend fun post(path: String, body: JsonElement): JsonElement = call(Request.Builder().url(url(path)).post(body.toString().toRequestBody(JSON)).build())
    /** Changes only the parts named in [body], all at once. */
    suspend fun patch(path: String, body: JsonElement): JsonElement = call(Request.Builder().url(url(path)).patch(body.toString().toRequestBody(JSON)).build())
    suspend fun delete(path: String): JsonElement = call(Request.Builder().url(url(path)).delete().build())

    private suspend fun call(request: Request): JsonElement = withContext(Dispatchers.IO) {
        http.newCall(request).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw refused(r.code, text)
            runCatching { Json.parseToJsonElement(text) }.getOrDefault(JsonNull)
        }
    }

    private fun refused(code: Int, text: String): CloudException {
        val said = runCatching { Json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        return CloudException(if (code == 401 || code == 403) "DENIED" else "HTTP_$code", if (code == 401 || code == 403) "That room can't be opened." else "Listening together isn't working right now. Try again in a bit.").also { com.daydreamin.app.platform.Log.w("Together", "refused: $code $said") }
    }

    /** Everything under [path], again each time any of it changes. Ends with an exception when the connection does. */
    fun watch(path: String): Flow<JsonElement> = callbackFlow {
        val call = streaming.newCall(Request.Builder().url(url(path)).header("Accept", "text/event-stream").build())
        // (Its own thread: it spends its life waiting for the next event.)
        thread(name = "room", isDaemon = true) {
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) throw refused(r.code, r.body?.string().orEmpty())
                    val source = r.body!!.source()
                    var event = ""; var tree: JsonElement = JsonNull
                    while (true) {
                        val line = source.readUtf8Line() ?: throw IOException("the stream ended")
                        when {
                            line.startsWith("event:") -> event = line.drop(6).trim()
                            line.startsWith("data:") -> when (event) {
                                "put", "patch" -> {
                                    val change = Json.parseToJsonElement(line.drop(5).trim()).jsonObject
                                    tree = tree.changed(change["path"]!!.jsonPrimitive.content, change["data"] ?: JsonNull, merge = event == "patch")
                                    trySend(tree)
                                }
                                "auth_revoked" -> throw IOException("the sign-in ran out")
                                "cancel" -> throw CloudException("DENIED", "That room can't be opened.")
                            }
                        }
                    }
                }
            } catch (e: Throwable) { close(e) }
        }
        awaitClose { call.cancel() }
    }

    private companion object { val JSON = "application/json; charset=utf-8".toMediaType() }
}

/** The tree with [data] put at [path] ("/a/b"); null takes that part out, as Firebase means it. */
internal fun JsonElement.changed(path: String, data: JsonElement, merge: Boolean = false): JsonElement {
    val keys = path.split('/').filter { it.isNotEmpty() }
    if (merge) return (data as? JsonObject).orEmpty().entries.fold(this) { t, (k, v) -> t.changed("$path/$k", v) }
    if (keys.isEmpty()) return data
    val here = (this as? JsonObject).orEmpty()
    val below = (here[keys[0]] ?: JsonNull).changed(keys.drop(1).joinToString("/"), data)
    val next = if (below is JsonNull) here - keys[0] else here + (keys[0] to below)
    return if (next.isEmpty()) JsonNull else JsonObject(next)
}
