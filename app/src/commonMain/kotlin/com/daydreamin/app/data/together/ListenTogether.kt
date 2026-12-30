package com.daydreamin.app.data.together

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.cloud.CloudException
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.platform.Log
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.ui.components.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class Room(
    val code: String,
    val hosting: Boolean,
    val people: List<String> = emptyList(),
    val hostName: String = "",
    /** False once you've paused or picked something yourself: your player is yours until you catch up. */
    val following: Boolean = true,
    val song: Song? = null,
    val connected: Boolean = true,
)

/**
 * The same song at the same moment on several phones and computers. One person hosts and their
 * player leads; everyone else's follows it, each streaming the song for themselves. Only what's
 * playing and people's first names go through the room, and the room goes when its host leaves.
 */
object ListenTogether {
    private const val TAG = "Together"
    private const val HEARTBEAT_MS = 25_000L
    /** Not heard from for this long: they've gone. */
    private const val GONE_MS = 100_000L
    private const val LETTERS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789" // nothing that reads as something else
    const val CODE_LENGTH = 6

    private val _room = MutableStateFlow<Room?>(null)
    val room: StateFlow<Room?> = _room
    private val api = RoomApi { Account.fresh()?.idToken ?: throw CloudException("SIGNED_OUT", "Sign in first.") }
    private var job: Job? = null
    /** The server's clock minus this device's. */
    private var clockGap = 0L
    @Volatile private var host: HostNow? = null
    private val json = Json { ignoreUnknownKeys = true }

    val isGuest: Boolean get() = _room.value?.hosting == false

    fun cleanCode(typed: String) = typed.uppercase().filter { it in LETTERS }.take(CODE_LENGTH)

    private suspend fun myName() = AppGraph.prefs.userName.first().trim().take(40).ifBlank { "Someone" }
    private fun uid() = Account.state.value.uid ?: throw CloudException("SIGNED_OUT", "Sign in first.")
    private fun serverNow() = System.currentTimeMillis() + clockGap

    /** Opens a room that follows this player. */
    suspend fun start() {
        leave()
        val me = uid(); val name = myName()
        var code = ""
        for (attempt in 1..3) {
            code = (1..CODE_LENGTH).map { LETTERS[java.security.SecureRandom().nextInt(LETTERS.length)] }.joinToString("")
            // (Someone else's code is refused: try another.)
            try { api.put("rooms/$code", buildJsonObject { put("host", me); put("hostName", name) }); break } catch (e: CloudException) { if (e.code != "DENIED" || attempt == 3) throw e }
        }
        requested.clear()
        beHere(code, me, name)
        _room.value = Room(code, hosting = true, hostName = name, people = listOf(name))
        job = AppGraph.appScope.launch {
            launch { watch(code) }
            launch { stayHere(code, me, name) }
            launch { lead(code) }
        }
    }

    suspend fun join(typed: String) {
        val code = cleanCode(typed)
        if (code.length != CODE_LENGTH) throw CloudException("BAD_CODE", "A room code has $CODE_LENGTH letters and numbers.")
        val me = uid(); val name = myName()
        val found = api.get("rooms/$code") as? JsonObject ?: throw CloudException("NO_ROOM", "There's no room with that code. Check it with whoever shared it.")
        if (found.text("host") == me) throw CloudException("OWN_ROOM", "That's your own room. To play on this device too, use “Your devices” instead.")
        leave()
        beHere(code, me, name)
        host = null
        _room.value = Room(code, hosting = false, hostName = found.text("hostName"))
        job = AppGraph.appScope.launch {
            launch { watch(code) }
            launch { stayHere(code, me, name) }
            launch { follow() }
        }
    }

    suspend fun leave() {
        val was = _room.value ?: return
        close()
        withContext(NonCancellable) {
            runCatching { if (was.hosting) api.delete("rooms/${was.code}") else api.delete("rooms/${was.code}/members/${uid()}") }
        }
    }

    private fun close() { _room.value = null; host = null; job?.cancel(); job = null }

    /** Back in step with the host after pausing or playing something else. */
    fun catchUp() { _room.update { it?.copy(following = true) }; loads.clear(); wasPlaying = false }

    /** A guest's song goes to the host's queue, so everyone hears it. */
    fun suggest(song: Song) {
        val code = _room.value?.code ?: return
        AppGraph.appScope.launch {
            try {
                api.post("rooms/$code/adds", buildJsonObject { put("by", uid()); put("name", myName()); put("song", json.encodeToString(song.copy(reason = null))) })
                Toaster.show("Added. It plays soon for everyone")
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Toaster.show("Couldn't add it. Check your connection.") }
        }
    }

    /** How far this player is behind the host's (for tests); null on another song. */
    internal fun apartMs(): Long? = host?.takeIf { it.song?.playId == PlayerController.meta.value.currentSong?.playId }?.let { it.positionAt(serverNow()) - PlayerController.progress.value.positionMs }

    // ---- being in the room

    /** Says I'm here, and learns the server's clock from its answer. */
    private suspend fun beHere(code: String, me: String, name: String) {
        val before = System.currentTimeMillis()
        val said = api.put("rooms/$code/members/$me", buildJsonObject { put("name", name); putJsonObject("at") { put(".sv", "timestamp") } }) as? JsonObject
        val after = System.currentTimeMillis()
        said?.get("at")?.jsonPrimitive?.longOrNull?.let { if (after - before < 4_000) clockGap = it - (before + after) / 2 }
    }

    private suspend fun stayHere(code: String, me: String, name: String) {
        while (true) { delay(HEARTBEAT_MS); quietly { beHere(code, me, name) } }
    }

    private suspend fun watch(code: String) {
        val handled = HashSet<String>()
        var failures = 0
        while (true) {
            try {
                api.watch("rooms/$code").collect { tree ->
                    failures = 0
                    val room = tree as? JsonObject ?: throw Ended()
                    if ("host" !in room) throw Ended()
                    take(code, room, handled)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Ended) {
                val hosting = _room.value?.hosting == true
                Toaster.show(if (hosting) "The room closed" else "The host ended the room")
                close(); return
            } catch (e: Exception) {
                Log.d(TAG, "connection: ${e.message}")
                if (e is CloudException && e.code == "DENIED" && ++failures >= 3) { Toaster.show("Left the room"); close(); return }
                _room.update { it?.copy(connected = false) }
                delay(2_000)
            }
        }
    }
    private class Ended : Exception()

    private suspend fun take(code: String, room: JsonObject, handled: MutableSet<String>) {
        val people = (room["members"] as? JsonObject).orEmpty().values.mapNotNull { it as? JsonObject }
            .filter { serverNow() - (it["at"]?.jsonPrimitive?.longOrNull ?: 0) < GONE_MS }.map { it.text("name") }.sorted()
        val now = (room["now"] as? JsonObject)?.let(::readNow)
        host = now
        _room.update { it?.copy(people = people, connected = true, song = now?.song) }
        if (_room.value?.hosting != true) return
        for ((id, add) in (room["adds"] as? JsonObject).orEmpty()) {
            if (!handled.add(id)) continue
            val song = runCatching { json.decodeFromString<Song>((add as JsonObject).text("song")) }.getOrNull()
            if (song != null && song.playId.isNotBlank()) withContext(Dispatchers.Main) {
                val queue = PlayerController.meta.value.queue
                PlayerController.setQueue(withRequest(queue, song, requested))
                requested += song.playId
                Toaster.show("${(add as JsonObject).text("name").take(40)} added “${song.title}”")
            }
            AppGraph.appScope.launch { quietly { api.delete("rooms/$code/adds/$id") } }
        }
    }

    /** Songs friends added, still to come. */
    private val requested = HashSet<String>()

    /** Up Next with a friend's [song] in it: next, but after what friends added before it. */
    internal fun withRequest(queue: List<Song>, song: Song, requested: Set<String>): List<Song> {
        val rest = queue.filterNot { it.playId == song.playId }
        val at = rest.takeWhile { it.playId in requested }.size
        return rest.take(at) + song + rest.drop(at)
    }

    // ---- leading

    private suspend fun lead(code: String) {
        var sent: HostNow? = null
        var sentAt = 0L
        while (true) {
            val now = withContext(Dispatchers.Main) {
                val m = PlayerController.meta.value; val p = PlayerController.progress.value
                HostNow(m.currentSong, m.queue.take(3), p.positionMs, serverNow(), m.isPlaying && !m.isBuffering)
            }
            val last = sent
            val moved = last != null && kotlin.math.abs(last.positionAt(now.atMs) - now.positionMs) > 1_200
            val changed = last == null || last.song?.playId != now.song?.playId || last.playing != now.playing || last.next.map { it.playId } != now.next.map { it.playId } || moved
            if (changed || System.currentTimeMillis() - sentAt > HEARTBEAT_MS) {
                // (Not sent: tried again on the next turn.)
                if (quietly { api.put("rooms/$code/now", writeNow(now)) }) { sent = now; sentAt = System.currentTimeMillis() }
            }
            delay(500)
        }
    }

    // ---- following

    private val loads = HashMap<String, Int>()
    private var wasPlaying = false

    private suspend fun follow() {
        var lastSeek = 0L; var lastLoad = 0L
        var asked: String? = null // the song this put on, as opposed to one you picked
        loads.clear(); wasPlaying = false
        PlayerController.awaitReady()
        while (true) {
            delay(500)
            val now = host ?: continue
            val clock = System.currentTimeMillis()
            if (serverNow() - now.atMs > GONE_MS) { Toaster.show("The host has gone, so the room closed"); AppGraph.appScope.launch { leave() }; return }
            withContext(Dispatchers.Main) {
                val m = PlayerController.meta.value; val p = PlayerController.progress.value
                val mine = MineNow(m.currentSong?.playId, p.positionMs, p.durationMs, m.isPlaying, m.isBuffering)
                val known = listOfNotNull(asked, now.song?.playId) + now.next.map { it.playId }
                val ending = mine.durationMs > 0 && now.positionAt(serverNow()) > mine.durationMs - 8_000
                val following = _room.value?.following == true
                if (following && asked != null && clock - lastLoad > 3_000) {
                    val pickedAnother = mine.playId != null && mine.playId !in known && !ending
                    val paused = wasPlaying && !mine.playing && !mine.buffering && now.playing && mine.playId == now.song?.playId && !ending
                    if (pickedAnother || paused) { _room.update { it?.copy(following = false) }; wasPlaying = false; return@withContext }
                }
                if (!following) {
                    // Pressing play on the room's song is asking to be back in step.
                    if (mine.playing && mine.playId == now.song?.playId && now.playing) catchUp()
                    return@withContext
                }
                wasPlaying = mine.playing
                val step = followStep(now, mine, serverNow())
                if (step != Step.Nothing) Log.d(TAG, "$step (at ${mine.positionMs}, host at ${now.positionAt(serverNow())})")
                when (step) {
                    Step.Nothing -> Unit
                    is Step.Load -> {
                        val tries = loads[step.song.playId] ?: 0
                        // A song that won't play here isn't asked for over and over: the next one will do.
                        if (tries < 2 && (asked != step.song.playId || clock - lastLoad > 15_000)) {
                            loads[step.song.playId] = tries + 1; asked = step.song.playId; lastLoad = clock; wasPlaying = false
                            PlayerController.playSong(step.song, now.next, autoFillQueue = false)
                        }
                    }
                    is Step.Seek -> if (clock - lastSeek > 4_000) { lastSeek = clock; PlayerController.seekTo(step.toMs) }
                    Step.Play -> if (clock - lastSeek > 1_500) { lastSeek = clock; asked = mine.playId; PlayerController.seekTo(now.positionAt(serverNow())); PlayerController.togglePlayPause() }
                    Step.Pause -> { wasPlaying = false; PlayerController.togglePlayPauseIfPlaying() }
                }
                if (mine.playId == now.song?.playId && m.queue.take(3).map { it.playId } != now.next.map { it.playId }) PlayerController.setQueue(now.next)
            }
        }
    }

    // ---- as stored

    internal fun writeNow(n: HostNow): JsonElement = buildJsonObject {
        n.song?.let { put("song", json.encodeToString(it.copy(reason = null))) }
        putJsonArray("next") { n.next.forEach { add(JsonPrimitive(json.encodeToString(it.copy(reason = null)))) } }
        put("pos", n.positionMs); put("at", n.atMs); put("playing", n.playing)
    }

    internal fun readNow(o: JsonObject): HostNow {
        fun song(e: JsonElement?) = e?.jsonPrimitive?.contentOrNull?.let { runCatching { json.decodeFromString<Song>(it) }.getOrNull() }
        return HostNow(song(o["song"]), (o["next"] as? JsonArray).orEmpty().mapNotNull { if (it is JsonNull) null else song(it) }, o["pos"]?.jsonPrimitive?.longOrNull ?: 0, o["at"]?.jsonPrimitive?.longOrNull ?: 0, o["playing"]?.jsonPrimitive?.booleanOrNull ?: false)
    }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private suspend fun quietly(work: suspend () -> Unit): Boolean =
        try { work(); true } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.d(TAG, "${e.message}"); false }
}
