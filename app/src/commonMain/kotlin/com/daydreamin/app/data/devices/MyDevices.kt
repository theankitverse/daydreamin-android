package com.daydreamin.app.data.devices

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.cloud.CloudException
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.scrobble.Scrobbler
import com.daydreamin.app.data.together.ListenTogether
import com.daydreamin.app.data.together.RoomApi
import com.daydreamin.app.platform.Log
import com.daydreamin.app.platform.steadyMillis
import com.daydreamin.app.platform.ThisDevice
import com.daydreamin.app.platform.thisDevice
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.ui.components.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File

/** One of your devices with Daydreamin open. [on]: it's playing along with the others. */
data class Device(val id: String, val name: String, val phone: Boolean, val me: Boolean, val on: Boolean, val playing: String?)

data class DevicesState(
    val devices: List<Device> = emptyList(),
    /** This device is playing along with others. */
    val linked: Boolean = false,
    val leading: Boolean = false,
    val problem: String? = null,
) {
    val others: List<Device> get() = devices.filterNot { it.me }
    val playingOn: Int get() = devices.count { it.on }
}

/**
 * The same account on several devices, playing the same thing at the same moment. Any of them can
 * be the one you touch: the last one you did something on leads, and the rest follow it.
 *
 * Under devices/<account> in the Realtime Database: list/<device> says who's here, and play holds
 * what's on: by (who leads), turn (goes up when another takes over), on (which devices), now, queue.
 */
object MyDevices {
    private const val TAG = "MyDevices"
    private const val BEAT_MS = 20_000L
    /** Alone, how often to look whether another device has come, or has switched this one on. */
    private const val LOOK_MS = 7_000L
    /** Not heard from for this long: closed, or offline. */
    private const val GONE_MS = 65_000L
    private const val TICK_MS = 250L
    private const val QUEUE_LIMIT = 100

    @Serializable
    private data class Saved(val id: String, val mark: String, val trimMs: Long = 0)

    private val json = Json { ignoreUnknownKeys = true }
    private val songs = ListSerializer(Song.serializer())
    private val _state = MutableStateFlow(DevicesState())
    val state: StateFlow<DevicesState> = _state
    private val _trim = MutableStateFlow(0L)
    /** This device's own correction, set by ear: speakers and Bluetooth add a delay no app can measure. */
    val trim: StateFlow<Long> = _trim

    /** The app is in front of you (a phone's in the background isn't, unless it plays). */
    val onScreen = MutableStateFlow(false)
    /** The card is open: look at once and keep looking. */
    val watching = MutableStateFlow(false)

    private val api = RoomApi { Account.fresh()?.idToken ?: throw CloudException("SIGNED_OUT", "Sign in first.") }
    private lateinit var file: File
    private lateinit var device: ThisDevice
    private lateinit var saved: Saved
    private val me: String get() = saved.id

    // As last heard from the cloud.
    @Volatile private var tree: JsonObject = JsonObject(emptyMap())
    @Volatile private var heardAt = 0L
    private val clock = ServerClock()
    private fun serverNow() = clock.now()

    private enum class Role { NONE, LEAD, FOLLOW }
    @Volatile private var role = Role.NONE
    @Volatile private var leaving = false
    /** This device was taken out while the others play on, even if that has ended too by the time anyone looks. */
    @Volatile private var switchedOff = false

    private fun heard(news: JsonObject) {
        val was = me in onDevices()
        tree = news; heardAt = steadyMillis()
        if (me in onDevices()) switchedOff = false else if (was && play() != null) switchedOff = true
        if (play() != null) nudges.trySend(Unit)
        show()
    }

    /** The device that leads tells Last.fm about what's playing, so this one mustn't as well. */
    val leadScrobbles: Boolean get() = role == Role.FOLLOW && (((tree["list"] as? JsonObject)?.get(play()?.text("by").orEmpty()) as? JsonObject)?.get("fm") as? JsonPrimitive)?.booleanOrNull == true

    /** How far behind the lead this device is, for tests. */
    internal val behindMs: Long? get() = if (role == Role.FOLLOW) following.behindMs else null
    internal val leading: Boolean get() = role == Role.LEAD

    fun start(filesDir: File) {
        file = File(filesDir, "device.json")
        ThisPlayer.start(AppGraph.appScope)
        AppGraph.appScope.launch(Dispatchers.IO) {
            device = thisDevice()
            val old = runCatching { json.decodeFromString(Saved.serializer(), file.readText()) }.getOrNull()
            saved = old?.takeIf { it.mark == device.mark } ?: Saved(java.util.UUID.randomUUID().toString().take(8), device.mark).also(::save)
            _trim.value = saved.trimMs
            val awake = combine(onScreen, PlayerController.meta.map { it.isPlaying }.distinctUntilChanged(), _state.map { it.linked }.distinctUntilChanged()) { a, b, c -> a || b || c }
            combine(Account.state.map { it.uid }.distinctUntilChanged(), awake.distinctUntilChanged()) { uid, on -> uid.takeIf { on } to uid }.distinctUntilChanged().collectLatest { (live, uid) ->
                if (live != null) live(live)
                else {
                    clear()
                    if (uid != null) quietly { api.delete("devices/$uid/list/$me") }
                }
            }
        }
    }

    private fun save(s: Saved) { runCatching { file.writeText(json.encodeToString(Saved.serializer(), s)) } }

    fun setTrim(ms: Long) {
        _trim.value = ms.coerceIn(-1_000, 1_000)
        following.remeasure()
        AppGraph.appScope.launch(Dispatchers.IO) { saved = saved.copy(trimMs = _trim.value); save(saved) }
    }

    private fun clear() {
        leaving = false; switchedOff = false; setRole(Role.NONE); tree = JsonObject(emptyMap()); leader = null
        _state.value = DevicesState()
    }

    /** Before signing out, or as the app closes: this device is no longer here. */
    suspend fun leave() {
        val uid = Account.state.value.uid ?: return
        if (!::saved.isInitialized) return
        val on = onDevices()
        leaving = true; setRole(Role.NONE)
        withTimeoutOrNull(1_500) {
            // (The others play on: if this one led, the next takes over.)
            if (me in on) quietly { api.delete("devices/$uid/play/on/$me") }
            quietly { api.delete("devices/$uid/list/$me") }
        }
    }

    /** It didn't come to leaving after all. */
    fun stay() { leaving = false }

    // ---- being here

    /** Alone, a look now and then is enough; a standing connection is kept only while another device is here too. */
    private suspend fun live(uid: String) = coroutineScope {
        launch { act(uid) }
        while (true) {
            val ok = quietly { beHere(uid); heard(api.get("devices/$uid") as? JsonObject ?: JsonObject(emptyMap())) }
            if (ok && (watching.value || others().isNotEmpty())) {
                val together = launch { stream(uid) }
                launch { repeat(4) { delay(400); quietly { beHere(uid) } } } // (a few more readings of the clock)
                var alone = 0
                while (alone < 3) { nap(BEAT_MS); quietly { beHere(uid) }; show(); alone = if (watching.value || others().isNotEmpty()) 0 else alone + 1 }
                together.cancel()
            } else nap(LOOK_MS)
        }
    }

    /** [ms], or until the card is opened. */
    private suspend fun nap(ms: Long) { if (watching.value) delay(ms) else withTimeoutOrNull(ms) { watching.first { it } } }

    private suspend fun beHere(uid: String) {
        if (leaving) return
        val m = PlayerController.meta.value
        val before = steadyMillis()
        val said = api.put("devices/$uid/list/$me", buildJsonObject {
            put("name", device.name.take(60)); put("phone", device.phone)
            if (m.isPlaying) m.currentSong?.let { put("song", it.title.take(120)) }
            if (Scrobbler.user != null) put("fm", true)
            putJsonObject("at") { put(".sv", "timestamp") }
        }) as? JsonObject
        val after = steadyMillis()
        _state.update { it.copy(problem = null) }
        said?.long("at")?.let { clock.read(before, after, it) }
    }

    private suspend fun stream(uid: String) {
        while (true) {
            try {
                api.watch("devices/$uid").collect { heard(it as? JsonObject ?: JsonObject(emptyMap())) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.d(TAG, "connection: ${e.message}") }
            delay(2_000)
        }
    }

    private fun play(): JsonObject? = tree["play"] as? JsonObject
    private fun onDevices(): List<String> = (play()?.get("on") as? JsonObject)?.keys.orEmpty().sorted()
    private fun isHere(id: String) = ((tree["list"] as? JsonObject)?.get(id) as? JsonObject)?.long("at").let { it != null && serverNow() - it < GONE_MS }
    private fun others() = (tree["list"] as? JsonObject)?.keys.orEmpty().filter { it != me && isHere(it) }

    private fun show() {
        val on = onDevices()
        val list = (tree["list"] as? JsonObject).orEmpty().filterKeys { it == me || isHere(it) }.map { (id, d) ->
            val o = d as? JsonObject ?: JsonObject(emptyMap())
            Device(id, if (id == me) device.name else o.text("name").take(60).ifBlank { "Another device" }, (o["phone"] as? JsonPrimitive)?.booleanOrNull == true, id == me, id in on, o.text("song").ifBlank { null })
        }.sortedWith(compareBy({ !it.me }, { it.name }))
        _state.update { it.copy(devices = list, linked = me in on, leading = me in on && play()?.text("by") == me) }
    }

    // ---- switching devices on and off

    /** Plays along on [id] too, or stops there. */
    fun toggle(id: String) {
        val uid = Account.state.value.uid ?: return
        AppGraph.appScope.launch {
            try {
                val on = onDevices()
                val play = play()
                when {
                    id in on -> {
                        val rest = on - id
                        // One left, and it leads: it simply plays on by itself.
                        if (rest.size == 1 && rest[0] == play?.text("by") || rest.isEmpty()) api.delete("devices/$uid/play") else api.delete("devices/$uid/play/on/$id")
                    }
                    play != null && on.isNotEmpty() -> api.put("devices/$uid/play/on/$id", JsonPrimitive(true))
                    else -> {
                        if (id == me || !ListenTogether.isGuest) {
                            // Whoever has the music leads: this device, or, switched on itself, the one that's playing.
                            val first = if (id != me) me else others().let { o -> o.firstOrNull { d -> _state.value.devices.any { it.id == d && it.playing != null } } ?: o.firstOrNull() } ?: return@launch
                            if (id == me && ListenTogether.isGuest) ListenTogether.leave()
                            if (first == me && PlayerController.meta.value.currentSong == null) { Toaster.show("Play something first"); return@launch }
                            api.put("devices/$uid/play", buildJsonObject {
                                put("by", first); put("turn", 1)
                                putJsonObject("on") { put(first, true); put(id, true) }
                            })
                        } else Toaster.show("Leave the room you're in first")
                    }
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.w(TAG, "toggle", e); Toaster.show("Couldn't reach your devices. Check your connection.")
            }
        }
    }

    // ---- in step

    private val following = Following(TAG, clock, { _trim.value }, { nowThere }, { queueRead })
    private var myTurn = 0
    private var leader: Leader? = null
    private var queueRaw: String? = null
    @Volatile private var queueRead: List<Song> = emptyList()
    /** What the leading device plays, as last heard. */
    private val nowThere: LeadNow? get() = (play()?.get("now") as? JsonObject)?.let { raw -> if (raw == nowRaw) nowRead else read(raw).also { nowRead = it; nowRaw = raw } }
    private var nowRaw: JsonObject? = null
    private var nowRead: LeadNow? = null

    /** Something changed here or there: look now rather than at the next tick. */
    private val nudges = Channel<Unit>(Channel.CONFLATED)

    private suspend fun act(uid: String) = coroutineScope {
        launch { ThisPlayer.changes().collect { nudges.trySend(Unit) } }
        while (true) {
            withTimeoutOrNull(if (leader?.settling == true || role == Role.FOLLOW && following.settling) 50L else TICK_MS) { nudges.receive() } // (often, while a start is being measured)
            try { tick(uid) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "tick", e); delay(1_000) }
        }
    }

    private suspend fun tick(uid: String) {
        if (leaving) return
        val play = play(); val on = onDevices()
        if (play == null || me !in on) {
            val had = role; val off = switchedOff
            switchedOff = false
            setRole(Role.NONE); leader = null
            // Switched off: it stops here. (When the whole thing ended, the one leading just plays on.)
            if (had == Role.FOLLOW || (had == Role.LEAD && (play != null || off))) { Log.d(TAG, "switched off"); withContext(Dispatchers.Main) { PlayerController.togglePlayPauseIfPlaying() } }
            return
        }
        if (ListenTogether.isGuest) { quietly { api.delete("devices/$uid/play/on/$me") }; return }
        val by = play.text("by"); val turn = play.int("turn")
        if (role == Role.NONE) {
            PlayerController.awaitReady()
            Log.d(TAG, "playing along, " + if (by == me) "leading" else "following")
            if (by == me) takeLead(turn) else setRole(Role.FOLLOW)
        }
        if (role == Role.LEAD && by != me && (turn > myTurn || turn == myTurn && by > me)) { Log.d(TAG, "another device leads now"); setRole(Role.FOLLOW); leader = null }
        if (role == Role.FOLLOW && by == me) takeLead(turn)
        if (role == Role.LEAD) { leadOn(uid, by, turn, on); return }

        // The one leading has gone (closed, offline, switched off): the first of the rest carries on.
        val connected = steadyMillis() - heardAt < 40_000
        val first = on.firstOrNull { it != by && (it == me || isHere(it)) }
        if (connected && first == me && (by !in on || !isHere(by))) { takeOver(uid, turn, "the lead has gone"); return }
        follow(uid, play, turn)
    }

    private fun takeLead(turn: Int) { setRole(Role.LEAD); myTurn = turn; leader = Leader(BEAT_MS) }

    private fun setRole(to: Role) {
        if (role == Role.FOLLOW && to != Role.FOLLOW) following.end()
        if (to == Role.FOLLOW) following.restart()
        role = to
    }

    private suspend fun takeOver(uid: String, turn: Int, why: String) {
        Log.d(TAG, "leading now: $why")
        takeLead(turn + 1)
        leadOn(uid, me, myTurn, onDevices())
    }

    private suspend fun leadOn(uid: String, by: String, turn: Int, on: List<String>) {
        // Nobody left to lead: back to being just a player.
        if (steadyMillis() - heardAt < 40_000) on.filter { it != me && !isHere(it) }.forEach { quietly { api.delete("devices/$uid/play/on/$it") } }
        if (on == listOf(me)) { quietly { api.delete("devices/$uid/play") }; return }
        val l = leader ?: return
        val now = l.exact(withContext(Dispatchers.Main) { ThisPlayer.asLead(serverNow()) })
        val queue = PlayerController.meta.value.queue.take(QUEUE_LIMIT).map(ThisPlayer::asPlayed)
        val at = steadyMillis()
        val mineThere = by == me && turn == myTurn
        if (!l.isNews(now, queue, at) && (mineThere || at - lastSent < 2_000)) return
        val sent = quietly {
            api.patch("devices/$uid/play", buildJsonObject {
                put("by", me); put("turn", myTurn); put("now", write(now))
                if (l.queueIsNews(queue) || !mineThere) put("queue", json.encodeToString(songs, queue))
            })
        }
        if (sent) { l.told(now, queue, at); lastSent = at } else delay(1_000)
    }
    private var lastSent = 0L

    private suspend fun follow(uid: String, play: JsonObject, turn: Int) {
        if (nowThere == null) return
        val raw = play.text("queue")
        if (raw != queueRaw) { queueRaw = raw; queueRead = runCatching { json.decodeFromString(songs, raw) }.getOrDefault(emptyList()) }
        val act = withContext(Dispatchers.Main) { following.step() }
        if (act is Act.TakeOver) takeOver(uid, turn, "you ${act.why.words} here")
    }

    // ---- as stored

    internal fun write(n: LeadNow): JsonObject = buildJsonObject {
        n.song?.let { put("song", json.encodeToString(Song.serializer(), it.copy(reason = null))) }
        put("pos", n.positionMs); put("at", n.atMs); put("playing", n.playing); put("wants", n.wants)
        n.fadeMs?.let { put("fade", it) }; if (n.loops) put("loops", true)
    }

    internal fun read(o: JsonObject) = LeadNow(
        runCatching { json.decodeFromString(Song.serializer(), o.text("song")) }.getOrNull(), o.long("pos") ?: 0, o.long("at") ?: 0,
        (o["playing"] as? JsonPrimitive)?.booleanOrNull == true, (o["wants"] as? JsonPrimitive)?.booleanOrNull == true,
        o.long("fade"), (o["loops"] as? JsonPrimitive)?.booleanOrNull == true,
    )

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull ?: 0

    private suspend fun quietly(work: suspend () -> Unit): Boolean =
        try { work(); true } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.d(TAG, "${e.message}")
            if (e is CloudException && e.code == "DENIED") _state.update { it.copy(problem = "Playing on several devices isn't switched on yet.") }
            false
        }
}
