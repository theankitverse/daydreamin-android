package com.daydreamin.app.data.cloud

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.Playlist
import com.daydreamin.app.data.recommend.SavedVibe
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.*

/** Two devices and a stand-in for the cloud that keeps Firestore's rules about versions. */
class LibrarySyncTest {
    private class Device(api: CloudApi, name: String) : LocalLibrary {
        var library = SyncedLibrary()
        var during: (() -> Unit)? = null
        private val sync = LibrarySync(api, this, Files.createTempDirectory("sync-$name").resolve("sync.json").toFile())
        override suspend fun read() = library
        override suspend fun update(change: (SyncedLibrary) -> SyncedLibrary): SyncedLibrary { library = change(library); val r = library; during?.also { during = null }?.invoke(); return r }
        fun sync() = runBlocking { sync.sync(session) }
        fun hasNews() = runBlocking { sync.hasNews(session.uid) }
    }

    private class Stored(val fields: JsonObject, val at: Long)
    private val docs = LinkedHashMap<String, Stored>()
    private var clock = 1_000_000L
    private var writes = 0
    private fun time(t: Long) = java.time.Instant.ofEpochMilli(t).plusNanos(1000).toString()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val body = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            fun reply(code: Int, json: String) { val b = json.toByteArray(); ex.sendResponseHeaders(code, b.size.toLong()); ex.responseBody.use { it.write(b) } }
            if (ex.requestURI.path.endsWith(":runQuery")) {
                val since = body["structuredQuery"]!!.jsonObject["where"]?.jsonObject?.get("fieldFilter")?.jsonObject?.get("value")?.jsonObject?.get("timestampValue")?.jsonPrimitive?.content
                val found = docs.entries.filter { since == null || java.time.Instant.parse(time(it.value.at)) > java.time.Instant.parse(since) }.sortedBy { it.value.at }
                reply(200, buildJsonArray { found.forEach { (n, d) -> add(buildJsonObject { putJsonObject("document") { put("name", n); put("fields", d.fields); put("updateTime", time(d.at)) } }) } }.toString())
            } else {
                val all = body["writes"]!!.jsonArray.map { it.jsonObject }
                val stale = all.any { w ->
                    val was = docs[w["update"]!!.jsonObject["name"]!!.jsonPrimitive.content]; val must = w["currentDocument"]!!.jsonObject
                    if (must["exists"] != null) was != null else was == null || time(was.at) != must["updateTime"]!!.jsonPrimitive.content
                }
                if (stale) reply(400, """{"error":{"code":400,"message":"the stored version does not match","status":"FAILED_PRECONDITION"}}""")
                else {
                    clock += 1000; writes += all.size
                    all.forEach { w -> val u = w["update"]!!.jsonObject; docs[u["name"]!!.jsonPrimitive.content] = Stored(u["fields"]!!.jsonObject, clock) }
                    reply(200, buildJsonObject { putJsonArray("writeResults") { all.forEach { add(buildJsonObject { put("updateTime", time(clock)) }) } }; put("commitTime", time(clock)) }.toString())
                }
            }
        }
        start()
    }
    private val api = CloudApi(storeUrl = "http://127.0.0.1:${server.address.port}")
    private val phone = Device(api, "phone"); private val pc = Device(api, "pc")
    @AfterTest fun stop() = server.stop(0)

    private fun s(id: String) = Song(id = id, title = "Song $id", artist = "Someone")
    private fun both() { phone.sync(); pc.sync(); phone.sync() }
    private fun ids(l: List<Song>) = l.map { it.playId }

    /** A change stamped a moment before one already seen, but stored after it, isn't in the news. It must not block syncing for good. */
    @Test fun aChangeThatSlippedByIsFoundWhenItClashes() {
        phone.library = SyncedLibrary(likes = listOf(s("a"))); both()
        pc.library = pc.library.copy(likes = pc.library.likes + s("b")); pc.sync()
        val name = docs.keys.single { it.endsWith("/likes") }
        docs[name] = Stored(docs[name]!!.fields, clock - 1001) // (as if from just before the phone's last look)
        phone.library = phone.library.copy(likes = phone.library.likes + s("c")); phone.sync()
        assertEquals(setOf("a", "b", "c"), ids(phone.library.likes).toSet())
    }

    @Test fun firstSignInKeepsEverythingFromBoth() {
        phone.library = SyncedLibrary(likes = listOf(s("a"), s("b")), playlists = listOf(Playlist("p1", "Phone", listOf(s("x")))))
        pc.library = SyncedLibrary(likes = listOf(s("b"), s("c")), playlists = listOf(Playlist("p2", "PC", listOf(s("y")))), vibes = listOf(SavedVibe("w:rain", "Rain", madeAtMs = 5)))
        both()
        assertEquals(setOf("a", "b", "c"), ids(phone.library.likes).toSet())
        assertEquals(setOf("Phone", "PC"), phone.library.playlists.map { it.name }.toSet())
        assertEquals(1, phone.library.vibes.size)
        assertEquals(phone.library.playlists.toSet(), pc.library.playlists.toSet())
        assertEquals(ids(phone.library.likes).toSet(), ids(pc.library.likes).toSet())
    }

    @Test fun removingSomethingRemovesItEverywhere() {
        phone.library = SyncedLibrary(likes = listOf(s("a"), s("b")), playlists = listOf(Playlist("p1", "One", listOf(s("x"), s("y"))), Playlist("p2", "Two")))
        both()
        phone.library = phone.library.copy(likes = listOf(s("a")), playlists = listOf(Playlist("p1", "One", listOf(s("y")))))
        pc.library = pc.library.copy(likes = pc.library.likes + s("c"))
        both()
        for (d in listOf(phone, pc)) {
            assertEquals(setOf("a", "c"), ids(d.library.likes).toSet())
            assertEquals(listOf("One"), d.library.playlists.map { it.name })
            assertEquals(listOf("y"), ids(d.library.playlists[0].songs))
        }
    }

    @Test fun oneSideRenamesTheOtherAddsSongs() {
        phone.library = SyncedLibrary(playlists = listOf(Playlist("p", "Old", listOf(s("x")))))
        both()
        phone.library = SyncedLibrary(playlists = listOf(Playlist("p", "New", listOf(s("x"), s("1")))))
        pc.library = SyncedLibrary(playlists = listOf(Playlist("p", "Old", listOf(s("x"), s("2")))))
        both()
        assertEquals(phone.library, pc.library)
        assertEquals("New", pc.library.playlists[0].name)
        assertEquals(setOf("x", "1", "2"), ids(pc.library.playlists[0].songs).toSet())
    }

    @Test fun deletedHereButChangedThereStays() {
        phone.library = SyncedLibrary(playlists = listOf(Playlist("p", "P", listOf(s("x")))))
        both()
        phone.library = SyncedLibrary()
        pc.library = SyncedLibrary(playlists = listOf(Playlist("p", "P", listOf(s("x"), s("new")))))
        pc.sync(); both()
        assertEquals(listOf("x", "new"), ids(phone.library.playlists.single().songs))
    }

    @Test fun anotherDeviceGettingInFirstLosesNothing() {
        phone.library = SyncedLibrary(likes = listOf(s("a")))
        both()
        phone.library = SyncedLibrary(likes = listOf(s("a"), s("fromPhone")))
        pc.library = SyncedLibrary(likes = listOf(s("a"), s("fromPc")))
        phone.during = { pc.sync() } // the pc sends its own between the phone's look and its send
        phone.sync(); pc.sync()
        assertEquals(setOf("a", "fromPhone", "fromPc"), ids(phone.library.likes).toSet())
        assertEquals(ids(phone.library.likes).toSet(), ids(pc.library.likes).toSet())
    }

    @Test fun aLikeMadeDuringSyncGoesOutNextTime() {
        phone.library = SyncedLibrary(likes = listOf(s("a")))
        phone.during = { phone.library = phone.library.copy(likes = phone.library.likes + s("late")) }
        phone.sync()
        assertTrue(phone.hasNews())
        both()
        assertEquals(setOf("a", "late"), ids(pc.library.likes).toSet())
    }

    @Test fun nothingNewSendsNothing() {
        phone.library = SyncedLibrary(likes = listOf(s("a")), history = listOf(s("h")), playlists = listOf(Playlist("p", "P"), Playlist("q", "Q")))
        both()
        val before = writes
        both(); both()
        assertEquals(before, writes)
        assertFalse(phone.hasNews()); assertFalse(pc.hasNews())
        assertEquals(phone.library, pc.library) // the same order too
    }

    @Test fun recentlyPlayedKeepsTheNewestFirst() {
        phone.library = SyncedLibrary(history = listOf(s("1")))
        both()
        phone.library = SyncedLibrary(history = listOf(s("2"), s("1")))
        pc.library = SyncedLibrary(history = listOf(s("3"), s("1")))
        both()
        assertEquals("1", ids(phone.library.history).last())
        assertEquals(phone.library.history, pc.library.history)
    }

    private companion object { val session = Session("me", "me@example.com", "r", "t", Long.MAX_VALUE) }
}
