package com.daydreamin.app.data.together

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.cloud.CloudException
import com.daydreamin.app.data.devices.Act
import com.daydreamin.app.data.devices.Following
import com.daydreamin.app.data.devices.LeadNow
import com.daydreamin.app.data.devices.Leader
import com.daydreamin.app.data.devices.MyDevices
import com.daydreamin.app.data.devices.ServerClock
import com.daydreamin.app.data.devices.ThisPlayer
import com.daydreamin.app.data.devices.YouDid
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.platform.Log
import com.daydreamin.app.platform.keepAwake
import com.daydreamin.app.platform.steadyMillis
import com.daydreamin.app.platform.whenNetworkChanges
import com.daydreamin.app.player.Entry
import com.daydreamin.app.player.Followed
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.ui.components.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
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
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Someone in the room. [away]: listening to something else, or paused, for now. */
data class Person(val id: String, val name: String, val host: Boolean, val me: Boolean, val away: Boolean = false)

/** Why your player isn't following the room right now. */
enum class Away { PAUSED, OWN_SONG }

data class Room(
    val code: String,
    val hosting: Boolean,
    val people: List<Person> = emptyList(),
    val hostName: String = "",
    /** Null while you're with the room; your player is yours until you catch up. */
    val away: Away? = null,
    val song: Song? = null,
    /** The host has the music on (or it's loading). */
    val playing: Boolean = false,
    val connected: Boolean = true,
    /** Friends can change the music too, not just add to it. */
    val open: Boolean = true,
    /** Lined up with the host, as far as can be heard. */
    val inStep: Boolean = false,
) {
    val following: Boolean get() = away == null
}

data class LastRoom(val code: String, val hostName: String, val hosting: Boolean, val at: Long) {
    fun write() = listOf(code, if (hosting) "host" else "guest", at, hostName).joinToString("|")
    companion object {
        fun read(raw: String): LastRoom? = raw.split('|', limit = 4).takeIf { it.size == 4 }?.let { (code, role, at, name) -> LastRoom(code, name, role == "host", at.toLongOrNull() ?: 0) }
    }
}

/** Someone tapped an emoji; it floats up on everyone's screen. */
data class Cheer(val id: Long, val emoji: String, val name: String)

/**
 * The same song at the same moment on several phones and computers. One person hosts and their
 * player leads; everyone else's follows it, each streaming the song for themselves. Only what's
 * playing and people's first names go through the room, and the room goes when its host leaves.
 *
 * Under rooms/<code> in the Realtime Database: now (what's on, by the host), queue (what's next),
 * members/<account> (who's here) and adds/<id> (what a guest asks for: a song to add, or [Wish]).
 * `now` keeps the shape versions before 1.11 wrote and read, so they can still be in a room with this one.
 */
object ListenTogether {
    private const val TAG = "Together"
    private const val TICK_MS = 250L
    /** While a start, or a correction, is being measured. */
    private const val CLOSE_TICK_MS = 50L
    private const val BEAT_MS = 15_000L
    /** How often everyone says they're here, which is also how soon a connection that died is noticed. */
    private const val HERE_MS = 7_000L
    /** Not heard from for this long: they've gone. */
    private const val GONE_MS = 65_000L
    /** A host that's paused may be a phone asleep in a pocket. */
    private const val HOST_PAUSED_GONE_MS = 20 * 60_000L
    private const val HOST_GONE_MS = 100_000L
    private const val QUEUE_LIMIT = 40
    private const val WISH_MS = 7_000L
    private const val LETTERS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789" // nothing that reads as something else
    const val CODE_LENGTH = 6
    val CHEERS = listOf("❤️", "🔥", "🎉", "😂", "😭", "💃")

    private val _room = MutableStateFlow<Room?>(null)
    val room: StateFlow<Room?> = _room
    private val _cheers = MutableSharedFlow<Cheer>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val cheers: SharedFlow<Cheer> = _cheers

    private val api = RoomApi { Account.fresh()?.idToken ?: throw CloudException("SIGNED_OUT", "Sign in first.") }
    private var job: Job? = null
    private val entering = Mutex()
    private val clock = ServerClock()
    private val json = Json { ignoreUnknownKeys = true }
    private val songs = ListSerializer(Song.serializer())
    /** Something changed here or in the room: look now rather than at the next tick. */
    private val nudges = Channel<Unit>(Channel.CONFLATED)

    /** The room you were last in, if it could still be there: to go back to after the app was closed, or by mistake. */
    val last: kotlinx.coroutines.flow.Flow<LastRoom?> by lazy { AppGraph.prefs.lastRoom.map { raw -> LastRoom.read(raw)?.takeIf { !it.hosting && System.currentTimeMillis() - it.at < 3 * 60 * 60_000L } } }

    /** At start: a room this device hosted when the app was killed is of no use to anyone. */
    suspend fun tidyUp() {
        val l = LastRoom.read(AppGraph.prefs.lastRoom.first())?.takeIf { it.hosting } ?: return
        withTimeoutOrNull(10_000) { Account.state.first { it.uid != null } } ?: return // (the account is still being read at this point)
        if ( _room.value?.code != l.code && quietly { api.delete("rooms/${l.code}") }) forget(l.code)
    }

    val isGuest: Boolean get() = _room.value?.hosting == false

    fun cleanCode(typed: String) = typed.uppercase().filter { it in LETTERS }.take(CODE_LENGTH)

    private suspend fun myName() = AppGraph.prefs.userName.first().trim().substringBefore(' ').take(40).ifBlank { "Someone" }
    private fun uid() = Account.state.value.uid ?: throw CloudException("SIGNED_OUT", "Sign in first.")

    /** Opens a room that follows this player. */
    suspend fun start() = entering.withLock {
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
        enter(Room(code, hosting = true, hostName = name, people = listOf(Person(me, name, host = true, me = true)), inStep = true), me, name) { lead(code) }
    }

    suspend fun join(typed: String) = entering.withLock {
        val code = cleanCode(typed)
        if (code.length != CODE_LENGTH) throw CloudException("BAD_CODE", "A room code has $CODE_LENGTH letters and numbers.")
        if (_room.value?.code == code) return@withLock
        val me = uid(); val name = myName()
        val found = api.get("rooms/$code") as? JsonObject ?: throw forget(code).let { CloudException("NO_ROOM", "There's no room with that code. It may have ended, so ask for a new one.") }
        if (found.text("host") == me) throw CloudException("OWN_ROOM", "That's your own room. To play on this device too, use “Your devices” instead.")
        leave()
        beHere(code, me, name)
        now = null; next = emptyList(); wish = null
        enter(Room(code, hosting = false, hostName = found.text("hostName")), me, name) { follow() }
    }

    private suspend fun enter(room: Room, me: String, name: String, play: suspend CoroutineScope.() -> Unit) {
        seen.clear(); cheered.clear(); echo = null
        _room.value = room
        AppGraph.prefs.setLastRoom(LastRoom(room.code, room.hostName, room.hosting, System.currentTimeMillis()).write())
        job = AppGraph.appScope.launch {
            launch { watch(room.code, me) }
            launch { stayHere(room.code, me, name) }
            launch { ThisPlayer.changes().collect { nudges.trySend(Unit) } }
            // While the music is paused nothing else keeps a phone listening for it to go on.
            launch { _room.map { it?.playing == true || it?.hosting == false && it.song == null }.distinctUntilChanged().collectLatest { on -> if (!on) { keepAwake(true); delay(10 * 60_000L) }; keepAwake(on) } }
            play()
        }
        whenNetworkChanges(TAG) { reconnect.trySend(Unit) }
    }

    /** (Only if it's still the one remembered: another may have been entered since.) */
    private suspend fun forget(code: String) = withContext(NonCancellable) { if (LastRoom.read(AppGraph.prefs.lastRoom.first())?.code == code) AppGraph.prefs.setLastRoom("") }

    suspend fun leave() {
        val was = _room.value ?: return
        close()
        if (was.hosting) forget(was.code)
        withContext(NonCancellable) {
            withTimeoutOrNull(5_000) { runCatching { if (was.hosting) api.delete("rooms/${was.code}") else api.delete("rooms/${was.code}/members/${uid()}") } }
        }
    }

    private fun close() {
        _room.value = null; now = null
        job?.cancel(); job = null
        keepAwake(false)
        Followed.comeBack = null
        following.end()
    }

    /** Play, after a pause here: straight in where the host is by now, without a moment of where this phone stopped. */
    private fun comeBack(): Boolean {
        val room = _room.value ?: return false; val host = now ?: return false
        if (room.away != Away.PAUSED || !room.connected || !host.playing) return false
        catchUp()
        lookAt(host)
        return true
    }

    /** The host decides whether friends can change the music, or only add songs. */
    fun setOpen(open: Boolean) { _room.update { if (it?.hosting == true) it.copy(open = open) else it }; nudges.trySend(Unit) }

    /** Back in step with the host after pausing or playing something else. */
    fun catchUp() {
        if (_room.value?.away == null) return
        _room.update { it?.copy(away = null) }
        following.restart(); wish = null
        sayWhere(); nudges.trySend(Unit)
    }

    private fun away(why: Away) { _room.update { it?.copy(away = why, inStep = false) }; following.end(); sayWhere() }

    /** Everyone sees who's with the room and who isn't, at once rather than at the next beat. */
    private fun sayWhere() {
        val room = _room.value ?: return
        AppGraph.appScope.launch { quietly { beHere(room.code, uid(), myName()) } }
    }

    /** A guest's song goes to the host's queue, so everyone hears it. */
    fun suggest(song: Song) {
        val room = _room.value ?: return
        AppGraph.appScope.launch {
            try {
                ask(room.code, json.encodeToString(Song.serializer(), toSend(ThisPlayer.asPlayed(song))))
                Toaster.show("Added. It plays soon for everyone")
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Toaster.show("Couldn't add it. Check your connection.") }
        }
    }

    /** (The room takes no more than 2,000 characters from a guest, and some uploads have names like essays.) */
    internal fun toSend(song: Song): Song {
        fun link(url: String) = url.takeIf { it.length <= 400 }.orEmpty()
        return song.copy(title = song.title.take(150), artist = song.artist.take(150), album = song.album.take(100), cover = link(song.cover), coverXl = link(song.coverXl), reason = null)
    }

    private suspend fun ask(code: String, what: String) = api.post("rooms/$code/adds", buildJsonObject { put("by", uid()); put("name", myName()); put("song", what) })

    /** An emoji for everyone. */
    fun cheer(emoji: String) {
        val room = _room.value ?: return
        val at = steadyMillis()
        if (at - lastCheer < 250) return
        lastCheer = at
        AppGraph.appScope.launch {
            val name = myName()
            _cheers.tryEmit(Cheer(++cheerId, emoji, name))
            quietly { api.patch("rooms/${room.code}/members/${uid()}", buildJsonObject { put("say", emoji); putJsonObject("sayAt") { put(".sv", "timestamp") } }) }
        }
    }
    private var lastCheer = 0L
    private var cheerId = 0L

    /** How far this player is behind the host's, for tests; null until it's known. */
    internal val behindMs: Long? get() = if (isGuest) following.behindMs else null

    // ---- being in the room

    /** What I last told the room about myself, as its server stamped it: it comes back to me, or the connection is dead. */
    @Volatile private var echo: Long? = null

    /** Says I'm here, and reads the server's clock off its answer. */
    private suspend fun beHere(code: String, me: String, name: String) {
        val away = _room.value?.let { it.code == code && it.away != null } == true
        val asked = steadyMillis()
        val said = api.put("rooms/$code/members/$me", buildJsonObject { put("name", name); putJsonObject("at") { put(".sv", "timestamp") }; if (away) put("away", true) }) as? JsonObject
        val heard = steadyMillis()
        said?.long("at")?.let { clock.read(asked, heard, it); echo = it }
    }

    private suspend fun stayHere(code: String, me: String, name: String) {
        // A few readings of the clock first, as one can be slow.
        repeat(5) { delay(300); quietly { beHere(code, me, name) } }
        while (true) {
            delay(HERE_MS)
            if (!quietly { beHere(code, me, name) }) continue
            // The room tells me what I just told it. If it doesn't, the connection has died without saying so
            // (as when the phone changes networks), and what the host does wouldn't arrive either.
            val mine = echo ?: continue
            if (withTimeoutOrNull(3_500) { while ((seen[me] ?: 0) < mine) delay(100); true } == null) { Log.d(TAG, "the connection has gone quiet"); reconnect.trySend(Unit) }
        }
    }

    private val reconnect = Channel<Unit>(Channel.CONFLATED)
    /** When each person was last heard from, by the server's clock. */
    private val seen = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val cheered = HashMap<String, Long>()
    @Volatile private var heardAt = 0L

    private suspend fun watch(code: String, me: String) {
        val handled = HashSet<String>()
        var refused = 0; var downSince = 0L
        while (true) {
            try {
                while (reconnect.tryReceive().isSuccess) Unit
                kotlinx.coroutines.coroutineScope {
                    val listening = launch {
                        api.watch("rooms/$code").collect { tree ->
                            refused = 0; downSince = 0
                            val room = tree as? JsonObject ?: throw Ended()
                            if ("host" !in room) throw Ended()
                            take(code, me, room, handled)
                        }
                    }
                    val dead = launch { reconnect.receive(); throw Quiet() }
                    listening.join(); dead.cancel()
                }
            } catch (e: Ended) {
                val hosting = _room.value?.hosting == true
                Toaster.show(if (hosting) "The room closed" else "${_room.value?.hostName?.ifBlank { null } ?: "The host"} ended the room", durationMs = 3_500)
                close(); forget(code); return
            } catch (e: Quiet) {
                Log.d(TAG, "connecting again")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "connection: ${e.message}")
                if (e is CloudException && e.code == "DENIED" && ++refused >= 3) { Toaster.show("Left the room"); close(); return }
                val at = steadyMillis()
                if (downSince == 0L) downSince = at
                // (A blink isn't worth mentioning; the music plays on through it.)
                if (at - downSince > 3_000) _room.update { it?.copy(connected = false) }
                delay(if (at - downSince < 1_000) 300 else 2_000)
            }
        }
    }
    private class Ended : Exception()
    private class Quiet : Exception()

    private suspend fun take(code: String, me: String, room: JsonObject, handled: MutableSet<String>) {
        heardAt = steadyMillis()
        val host = room.text("host")
        val members = (room["members"] as? JsonObject).orEmpty().mapNotNull { (id, m) -> (m as? JsonObject)?.let { id to it } }
        for ((id, m) in members) {
            seen[id] = m.long("at") ?: 0
            val saidAt = m.long("sayAt") ?: continue
            val before = cheered.put(id, saidAt)
            if (id != me && before != saidAt && clock.now() - saidAt < 5_000) m.text("say").take(8).takeIf { it.isNotBlank() }?.let { _cheers.tryEmit(Cheer(++cheerId, it, m.text("name").take(40))) }
        }
        val people = members.filter { (id, m) -> id == me || clock.now() - (m.long("at") ?: 0) < GONE_MS }
            .map { (id, m) -> Person(id, m.text("name").trim().substringBefore(' ').ifBlank { "Someone" }.take(40), id == host, id == me, m.flag("away")) }
            .sortedWith(compareBy({ !it.host }, { !it.me }, { it.name }))
        val hosting = _room.value?.hosting == true
        if (!hosting) {
            val told = room["now"] as? JsonObject
            now = told?.let(::readNow)
            next = readQueue(room, told)
            nudges.trySend(Unit)
            _room.update { it?.copy(people = people, connected = true, song = now?.song, playing = now?.wants == true, open = told.flag("open")) }
            return
        }
        _room.update { it?.copy(people = people, connected = true) }
        for ((id, add) in (room["adds"] as? JsonObject).orEmpty().entries.sortedBy { it.key }) {
            if (!handled.add(id)) continue
            (add as? JsonObject)?.let { asked(it.text("name").trim().substringBefore(' ').take(40).ifBlank { "Someone" }, it.text("song")) }
            AppGraph.appScope.launch { quietly { api.delete("rooms/$code/adds/$id") } }
        }
    }

    /** What a guest wants of the music, where friends may change it: written as [Wish.write] where a song to add would be. */
    internal sealed interface Wish {
        val at: Long
        data class Play(val song: Song, override val at: Long) : Wish
        data class Seek(val playId: String, val toMs: Long, override val at: Long) : Wish

        companion object {
            private val json = Json { ignoreUnknownKeys = true }
            fun write(w: Wish): String = buildJsonObject {
                put("at", w.at)
                when (w) {
                    is Play -> { put("do", "play"); put("with", json.encodeToString(Song.serializer(), toSend(w.song))) }
                    is Seek -> { put("do", "seek"); put("on", w.playId); put("to", w.toMs) }
                }
            }.toString()

            fun read(text: String): Wish? = runCatching {
                val o = json.parseToJsonElement(text) as JsonObject; val at = o.long("at") ?: 0
                when (o.text("do")) {
                    "play" -> Play(json.decodeFromString(Song.serializer(), o.text("with")), at).takeIf { it.song.playId.isNotBlank() }
                    "seek" -> Seek(o.text("on"), o.long("to") ?: return null, at)
                    else -> null
                }
            }.getOrNull()
        }
    }

    /** Hosting: a friend asked for something. */
    private suspend fun asked(name: String, what: String) {
        when (val wish = Wish.read(what)) {
            is Wish -> {
                // (Asked while this phone was out of reach: too late to be what anyone wants now.)
                if (_room.value?.open != true || clock.now() - wish.at > 12_000) return
                withContext(Dispatchers.Main) {
                    val m = PlayerController.meta.value
                    when (wish) {
                        is Wish.Play -> when {
                            m.currentSong?.playId == wish.song.playId -> if (!PlayerController.wantsToPlay) PlayerController.togglePlayPause()
                            m.queue.firstOrNull()?.playId == wish.song.playId -> { PlayerController.moveOn(); Toaster.show("$name skipped to “${wish.song.title}”") }
                            else -> {
                                PlayerController.playSong(wish.song, m.queue.filterNot { it.playId == wish.song.playId }, autoFillQueue = m.queue.isEmpty())
                                Toaster.show("$name played “${wish.song.title}”")
                            }
                        }
                        // (To where that friend is by now, so that they hear no jump back.)
                        is Wish.Seek -> if (m.currentSong?.playId == wish.playId) PlayerController.seekTo(wish.toMs + if (PlayerController.wantsToPlay) (clock.now() - wish.at).coerceAtLeast(0) else 0)
                    }
                }
            }
            null -> {
                val song = runCatching { json.decodeFromString(Song.serializer(), what) }.getOrNull()?.takeIf { it.playId.isNotBlank() } ?: return
                withContext(Dispatchers.Main) {
                    val m = PlayerController.meta.value
                    if (m.currentSong == null) PlayerController.playSong(song)
                    else if (m.currentSong.playId != song.playId) PlayerController.setQueue(withRequest(m.queue, song, requested))
                    requested += song.playId
                    Toaster.show("$name added “${song.title}”")
                }
            }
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
        val leader = Leader(BEAT_MS)
        var toldOpen: Boolean? = null
        PlayerController.awaitReady()
        while (true) {
            val open = _room.value?.open == true
            val now = leader.exact(withContext(Dispatchers.Main) { ThisPlayer.asLead(clock.now()) })
            val queue = PlayerController.meta.value.queue.take(QUEUE_LIMIT).map(ThisPlayer::asPlayed)
            val at = steadyMillis()
            _room.update { if (it != null && (it.song?.playId != now.song?.playId || it.playing != now.wants)) it.copy(song = now.song, playing = now.wants) else it }
            if (leader.isNews(now, queue, at) || open != toldOpen) {
                // (Not sent: tried again on the next turn.)
                val sent = quietly {
                    api.patch("rooms/$code", buildJsonObject {
                        put("now", writeNow(now, queue, open))
                        if (leader.queueIsNews(queue)) put("queue", json.encodeToString(songs, queue))
                    })
                }
                if (sent) { leader.told(now, queue, at); toldOpen = open } else delay(1_000)
            }
            withTimeoutOrNull(if (leader.settling) CLOSE_TICK_MS else TICK_MS) { nudges.receive() }
        }
    }

    // ---- following

    /** What the host plays, and what comes after it, as last heard. */
    @Volatile private var now: LeadNow? = null
    @Volatile private var next: List<Song> = emptyList()
    private val following = Following(TAG, clock, { MyDevices.trim.value }, { now }, { next })
    fun remeasure() = following.remeasure()

    /** What you just did here, asked of the host and not yet done there. */
    private class Wished(val done: (LeadNow) -> Boolean, val until: Long, val onNo: () -> Unit)
    private var wish: Wished? = null

    private suspend fun follow() {
        following.restart()
        Followed.comeBack = ::comeBack
        PlayerController.awaitReady()
        while (true) {
            withTimeoutOrNull(if (following.settling) CLOSE_TICK_MS else TICK_MS) { nudges.receive() }
            val host = now ?: continue
            val here = steadyMillis()
            // (Only when the room can be heard: out of reach myself, I don't know what the host does.)
            if (here - heardAt < 40_000 && clock.now() - host.atMs > (if (host.wants) HOST_GONE_MS else HOST_PAUSED_GONE_MS)) {
                Toaster.show("${_room.value?.hostName?.ifBlank { null } ?: "The host"} has gone, so the room closed", durationMs = 3_500)
                AppGraph.appScope.launch { leave() }
                return
            }
            withContext(Dispatchers.Main) { lookAt(host) }
        }
    }

    private fun lookAt(host: LeadNow) {
        val room = _room.value ?: return
        val m = PlayerController.meta.value
        if (room.away != null) {
            // Play, after a pause, is asking to be back in step; so is playing the room's song.
            val back = PlayerController.wantsToPlay && host.wants && (room.away == Away.PAUSED || m.currentSong?.playId == host.song?.playId)
            if (back) catchUp()
            return
        }
        wish?.let {
            when {
                it.done(host) -> { wish = null; following.restart() }
                steadyMillis() < it.until -> return
                else -> { wish = null; it.onNo(); return }
            }
        }
        val act = following.step()
        if (act is Act.TakeOver) youDid(act.why, host, room)
        val behind = following.behindMs
        val inStep = behind != null && kotlin.math.abs(behind) < 120 && m.isPlaying && !m.isBuffering
        if (room.inStep != inStep) _room.update { it?.copy(inStep = inStep) }
    }

    private fun youDid(what: YouDid, host: LeadNow, room: Room) {
        val name = room.hostName.ifBlank { "The host" }
        val song = PlayerController.meta.value.currentSong
        Log.d(TAG, "you ${what.words} here")
        when (what) {
            YouDid.PAUSED -> away(Away.PAUSED)
            YouDid.PLAYED -> { PlayerController.togglePlayPauseIfPlaying(); following.restart(); Toaster.show("$name has paused the music") }
            YouDid.REQUEUED -> { following.restart(); Toaster.show("Up Next is $name's here. Add songs and they play for everyone", durationMs = 3_000) }
            YouDid.PICKED -> if (song != null && room.open) {
                // Everyone's music changes. This phone waits, loaded, so that all of them start together.
                fun there() = now?.takeIf { it.song?.playId == song.playId && it.playing }
                PlayerController.hold(Entry(
                    atMs = { readyIn -> there()?.let { it.positionAt(clock.now()) + readyIn } ?: 0 }, plays = { there() != null },
                    startsIn = { at -> there()?.let { at - it.positionAt(clock.now()) } ?: 0 },
                ))
                wish(room.code, Wish.Play(ThisPlayer.asPlayed(song), clock.now()), { it.song?.playId == song.playId }) {
                    if (!PlayerController.wantsToPlay) PlayerController.togglePlayPause()
                    away(Away.OWN_SONG)
                }
            } else away(Away.OWN_SONG)
            YouDid.MOVED -> {
                val to = PlayerController.heardAtMs()
                if (room.open && to != null && song != null) {
                    val before = host.atMs
                    wish(room.code, Wish.Seek(song.playId, to, clock.now()), { it.atMs > before && kotlin.math.abs(it.positionAt(clock.now()) - to) < WISH_MS + 3_000 }) { following.restart() }
                } else following.restart()
            }
        }
    }

    private fun wish(code: String, what: Wish, done: (LeadNow) -> Boolean, onNo: () -> Unit) {
        wish = Wished(done, steadyMillis() + WISH_MS, onNo)
        AppGraph.appScope.launch {
            if (!quietly { ask(code, Wish.write(what)) }) { wish = Wished({ false }, 0, onNo); Toaster.show("Couldn't reach the room. Check your connection.") }
        }
    }

    // ---- as stored

    internal fun writeNow(n: LeadNow, queue: List<Song>, open: Boolean): JsonObject = buildJsonObject {
        n.song?.let { put("song", json.encodeToString(Song.serializer(), it.copy(reason = null))) }
        // (Versions before 1.11 read the next three here; later ones read the room's queue.)
        putJsonArray("next") { queue.take(3).forEach { add(JsonPrimitive(json.encodeToString(Song.serializer(), it.copy(reason = null)))) } }
        put("pos", n.positionMs); put("at", n.atMs); put("playing", n.playing); put("wants", n.wants); put("open", open)
        n.fadeMs?.let { put("fade", it) }; if (n.loops) put("loops", true)
    }

    internal fun readNow(o: JsonObject): LeadNow {
        val playing = o.flag("playing")
        // (Versions before 1.11 don't say "wants": not playing is paused there.)
        return LeadNow(song(o["song"]), o.long("pos") ?: 0, o.long("at") ?: 0, playing, if ("wants" in o) o.flag("wants") else playing, o.long("fade"), o.flag("loops"))
    }

    private fun song(e: JsonElement?) = (e as? JsonPrimitive)?.contentOrNull?.let { runCatching { json.decodeFromString(Song.serializer(), it) }.getOrNull() }

    private var queueRaw: String? = null
    private var queueRead: List<Song> = emptyList()
    internal fun readQueue(room: JsonObject, now: JsonObject?): List<Song> {
        val raw = room.text("queue")
        if (raw.isEmpty()) return (now?.get("next") as? JsonArray).orEmpty().mapNotNull { if (it is JsonNull) null else song(it) }
        if (raw != queueRaw) { queueRead = runCatching { json.decodeFromString(songs, raw) }.getOrDefault(emptyList()); queueRaw = raw }
        return queueRead
    }

    private suspend fun quietly(work: suspend () -> Unit): Boolean =
        try { work(); true } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.d(TAG, "${e.message}"); false }
}

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
private fun JsonObject?.flag(key: String) = (this?.get(key) as? JsonPrimitive)?.booleanOrNull == true
