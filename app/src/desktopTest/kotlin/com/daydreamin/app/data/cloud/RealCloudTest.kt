package com.daydreamin.app.data.cloud

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.AppPreferences
import com.daydreamin.app.data.prefs.Playlist
import com.daydreamin.app.data.recommend.SavedVibe
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.together.ListenTogether
import com.daydreamin.app.data.together.RoomApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assume
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

/**
 * The real Firebase project and its rules, with two throwaway accounts that are deleted again.
 * Only with the project owner's OK: DAYDREAMIN_REAL_CLOUD=<file to keep the two logins in until they're gone>.
 */
class RealCloudTest {
    private class Device(api: CloudApi, var library: SyncedLibrary) : LocalLibrary {
        val sync = LibrarySync(api, this, Files.createTempDirectory("sync").resolve("sync.json").toFile())
        override suspend fun read() = library
        override suspend fun update(change: (SyncedLibrary) -> SyncedLibrary): SyncedLibrary { library = change(library); return library }
    }
    private val problems = mutableListOf<String>()
    private suspend fun check(what: String, work: suspend () -> Boolean) {
        val r = runCatching { work() }
        val ok = r.getOrNull() == true
        println("CHECK ${if (ok) "ok  " else "FAIL"} $what ${r.exceptionOrNull()?.let { "(${(it as? CloudException)?.code ?: it})" } ?: ""}")
        if (!ok) problems += what
    }
    private suspend fun refused(work: suspend () -> Unit): Boolean =
        try { work(); false } catch (e: CloudException) { if (e.code in setOf("PERMISSION_DENIED", "DENIED")) true else throw e }
    private fun s(id: String) = Song(id = id, title = "Song $id", artist = "Test")

    @Test fun accountsSyncAndRooms() {
        val file = System.getenv("DAYDREAMIN_REAL_CLOUD"); Assume.assumeTrue(file != null)
        assertNull(CloudConfig.testServer)
        val logins = (1..2).map { "daydreamin-test-${UUID.randomUUID()}@example.com" to UUID.randomUUID().toString() }
        File(file!!).writeText(logins.joinToString("\n") { "${it.first} ${it.second}" })
        val api = CloudApi()
        val dir = Files.createTempDirectory("real").toFile()
        val uids = mutableListOf<String>()
        runBlocking {
            try {
                TasteProfile.init(dir)
                AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "p.preferences_pb") }, dir), 0)
                val b = api.signUp(logins[1].first, logins[1].second); uids += b.uid
                check("the app makes an account") { Account.signUp(logins[0].first, logins[0].second); Account.state.value.uid != null }
                val a = api.signIn(logins[0].first, logins[0].second); uids += a.uid
                check("a sign-in renews") { api.refresh(a).idToken.isNotEmpty() }

                // Sync: two devices on B's account.
                val phone = Device(api, SyncedLibrary(likes = listOf(s("a")), history = listOf(s("h")), playlists = listOf(Playlist("p1", "Phone", listOf(s("x"))))))
                val pc = Device(api, SyncedLibrary(likes = listOf(s("b")), playlists = listOf(Playlist("p2", "PC", listOf(s("y")))), vibes = listOf(SavedVibe("w:rain", "Rain", madeAtMs = 5))))
                suspend fun both() { phone.sync.sync(b); pc.sync.sync(b); phone.sync.sync(b) }
                check("both devices end up with everything") {
                    both()
                    phone.library.likes.map { it.id }.toSet() == setOf("a", "b") && pc.library.playlists.size == 2 && phone.library.playlists.size == 2 && phone.library.vibes.size == 1 && pc.library.history.size == 1
                }
                check("removing and adding reach the other device") {
                    phone.library = phone.library.copy(likes = phone.library.likes.filter { it.id != "a" }, playlists = phone.library.playlists.filter { it.id != "p2" })
                    pc.library = pc.library.copy(likes = pc.library.likes + s("c"))
                    both()
                    listOf(phone, pc).all { d -> d.library.likes.map { it.id }.toSet() == setOf("b", "c") && d.library.playlists.map { it.id } == listOf("p1") }
                }
                check("another account can't read that library") { refused { api.changed(a.copy(uid = b.uid), null) } }
                check("another account can't write to it") { refused { api.commit(a.copy(uid = b.uid), listOf(CloudWrite("intruder", byteArrayOf(1), null))) } }

                // Rooms: the app hosts as A; B is the friend.
                val friend = RoomApi { b.idToken }
                var code = ""
                check("the app opens a room") { ListenTogether.start(); code = ListenTogether.room.value!!.code; true }
                if (code.isNotEmpty()) {
                    val at = "rooms/$code"
                    val song = s("friend")
                    val add = buildJsonObject { put("by", b.uid); put("name", "Friend"); put("song", Json.encodeToString(song)) }
                    check("someone outside the room can't add songs") { refused { friend.post("$at/adds", add) } }
                    check("a friend sees the room by its code") { (friend.get(at) as JsonObject)["host"]!!.jsonPrimitive.content == a.uid }
                    check("a friend joins, and the host sees them") {
                        friend.put("$at/members/${b.uid}", buildJsonObject { put("name", "Friend"); putJsonObject("at") { put(".sv", "timestamp") } })
                        withTimeout(10_000) { ListenTogether.room.first { it != null && it.people.any { p -> p.name == "Friend" } } }; true
                    }
                    check("the host's player state arrives live") { withTimeout(10_000) { friend.watch(at).first { (it as? JsonObject)?.get("now") != null } }; true }
                    check("a friend's song reaches the host's queue") {
                        friend.post("$at/adds", add)
                        withTimeout(10_000) { com.daydreamin.app.player.PlayerController.meta.first { m -> (m.queue + listOfNotNull(m.currentSong)).any { it.playId == song.playId } } }
                        withTimeout(10_000) { while ((friend.get(at) as JsonObject)["adds"] != null) delay(300) }; true
                    }
                    check("a friend can't add a song in the host's name") { refused { friend.post("$at/adds", JsonObject(add + ("by" to JsonPrimitive(a.uid)))) } }
                    check("a friend can't change what's playing") { refused { friend.put("$at/now", buildJsonObject { put("playing", true) }) } }
                    check("a friend can't take the room over") { refused { friend.put("$at/host", JsonPrimitive(b.uid)) } }
                    check("a friend can't close the room") { refused { friend.delete(at) } }
                    check("nobody can list the rooms") { refused { friend.get("rooms") } }
                    check("a friend leaves") { friend.delete("$at/members/${b.uid}"); withTimeout(10_000) { ListenTogether.room.first { it != null && it.people.none { p -> p.name == "Friend" } } }; true }
                    check("the room is gone when the host leaves") { ListenTogether.leave(); friend.get(at) is JsonNull }
                }

                check("the app deletes the account and all it stored") {
                    Account.delete(logins[0].second)
                    Account.state.value.uid == null && api.changed(a, null).isEmpty()
                }
            } finally {
                runCatching { ListenTogether.leave() }
                for ((email, password) in logins) runCatching {
                    val s = api.signIn(email, password); api.wipe(s, api.changed(s, null).map { it.name })
                    check("nothing is left of the second account") { api.changed(s, null).isEmpty() }
                    api.deleteAccount(s)
                }
                val left = logins.filter { (e, p) -> runCatching { api.signIn(e, p) }.exceptionOrNull().let { (it as? CloudException)?.code != "INVALID_LOGIN_CREDENTIALS" } }
                println("CHECK accounts made ${uids.size}, still there: ${left.size}")
                if (left.isEmpty()) File(file).delete() else problems += "accounts left behind"
            }
        }
        assertEquals(emptyList(), problems)
    }
}
