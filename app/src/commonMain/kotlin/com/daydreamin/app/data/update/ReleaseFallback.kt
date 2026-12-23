package com.daydreamin.app.data.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * A second way to a release's files. GitHub's download addresses have been down (HTTP 504) while its
 * API still served the same files, so a failed download asks there before giving up. Whatever comes
 * back is checked against the release's size and SHA-256 all the same.
 */
internal object ReleaseFallback {
    private val address = Regex("""^https://github\.com/([^/]+/[^/]+)/releases/download/([^/]+)/([^/?]+)""")

    fun open(client: OkHttpClient, url: String): Response {
        var problem: IOException? = null
        val direct = try { client.newCall(Request.Builder().url(url).build()).execute() } catch (e: IOException) { problem = e; null }
        if (direct != null) {
            if (direct.isSuccessful) return direct
            problem = IOException("the download failed (HTTP ${direct.code})")
            direct.close()
        }
        val other = runCatching { throughApi(client, url) }.getOrNull()
        return other ?: throw problem!!
    }

    private fun throughApi(client: OkHttpClient, url: String): Response? {
        val (repo, tag, name) = address.find(url)?.destructured ?: return null
        val listing = client.newCall(Request.Builder().url("https://api.github.com/repos/$repo/releases/tags/$tag").header("Accept", "application/vnd.github+json").build()).execute()
            .use { if (it.isSuccessful) it.body?.string() else null } ?: return null
        val asset = assetUrl(listing, name) ?: return null
        val response = client.newCall(Request.Builder().url(asset).header("Accept", "application/octet-stream").build()).execute()
        if (response.isSuccessful) return response
        response.close()
        return null
    }

    internal fun assetUrl(listing: String, name: String): String? = Json.parseToJsonElement(listing).jsonObject["assets"]?.jsonArray
        ?.map { it.jsonObject }?.firstOrNull { it["name"]?.jsonPrimitive?.content == name }?.get("url")?.jsonPrimitive?.content
        ?.takeIf { it.startsWith("https://api.github.com/") }
}
