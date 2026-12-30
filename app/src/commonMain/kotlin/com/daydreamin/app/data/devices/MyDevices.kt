package com.daydreamin.app.data.devices

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.cloud.Account
import com.daydreamin.app.data.cloud.CloudException
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.scrobble.Scrobbler
import com.daydreamin.app.data.together.ListenTogether
import com.daydreamin.app.data.together.RoomApi
import com.daydreamin.app.platform.Log
import com.daydreamin.app.platform.ThisDevice
import com.daydreamin.app.platform.thisDevice
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.ui.components.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import kotlin.math.abs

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
    /** The server's clock minus this device's, from the quickest answers (their halves are the most even). */
    @Volatile private var clockGap = 0L
    private val clockReadings = ArrayDeque<Pair<Long, Long>>()
    private fun serverNow() = System.currentTimeMillis() + clockGap

    private enum class Role { NONE, LEAD, FOLLOW }
    @Volatile private var role = Role.NONE
    @Volatile private var leaving = false
    /** This device was taken out while the others play on, even if that has ended too by the time anyone looks. */
    @Volatile private var switchedOff = false

    private fun heard(news: JsonObject) {
        val was = me in onDevices()
        tree = news; heardAt = System.currentTimeMillis()
        if (me in onDevices()) switchedOff = false else if (was && play() != null) switchedOff = true
        show()
    }

    /** The device that leads tells Last.fm about what's playing, so this one mustn't as well. */
    val leadScrobbles: Boolean get() = role == Role.FOLLOW && (((tree["list"] as? JsonObject)?.get(play()?.text("by").orEmpty()) as? JsonObject)?.get("fm") as? JsonPrimitive)?.booleanOrNull == true

    /** How far behind the lead this device is, for tests. */
    internal val behindMs: Long? get() = if (role == Role.FOLLOW) follower.behindMs else null
    internal val leading: Boolean get() = role == Role.LEAD

    fun start(filesDir: File) {
        file = File(filesDir, "device.json")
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
        follower.remeasure()
        AppGraph.appScope.launch(Dispatchers.IO) { saved = saved.copy(trimMs = _trim.value); save(saved) }
    }

    private fun clear() {
        leaving = false; switchedOff = false; role = Role.NONE; tree = JsonObject(emptyMap()); lead = null
        _state.value = DevicesState()
    }

    /** Before signing out, or as the app closes: this device is no longer here. */
    suspend fun leave() {
        val uid = Account.state.value.uid ?: return
        if (!::saved.isInitialized) return
        val on = onDevices()
        leaving = true; role = Role.NONE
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
        val before = System.currentTimeMillis()
        val said = api.put("devices/$uid/list/$me", buildJsonObject {
            put("name", device.name.take(60)); put("phone", device.phone)
            if (m.isPlaying) m.currentSong?.let { put("song", it.title.take(120)) }
            if (Scrobbler.user != null) put("fm", true)
            putJsonObject("at") { put(".sv", "timestamp") }
        }) as? JsonObject
        val after = System.currentTimeMillis()
        _state.update { it.copy(problem = null) }
        val at = said?.long("at") ?: return
        synchronized(clockReadings) {
            if (clockReadings.size == 8) clockReadings.removeFirst()
            clockReadings.addLast((after - before) to at - (before + after) / 2)
            clockGap = clockReadings.minBy { it.first }.second
        }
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

    private var follower = Follower()
    private var myTurn = 0
    private var ticks = 0
    private var lead: Leading? = null
    private var queueRaw: String? = null
    private var queueRead: List<Song> = emptyList()

    /** What this device last told the others, while it leads. */
    private class Leading { val steady = Steady(); var sent: LeadNow? = null; var sentAt = 0L; var queue: List<String>? = null; var songId: String? = null }

    private suspend fun act(uid: String) {
        while (true) {
            delay(TICK_MS)
            try { tick(uid) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "tick", e); delay(1_000) }
        }
    }

    private suspend fun tick(uid: String) {
        if (leaving) return
        val play = play(); val on = onDevices()
        if (play == null || me !in on) {
            val had = role; val off = switchedOff
            switchedOff = false
            role = Role.NONE; lead = null
            // Switched off: it stops here. (When the whole thing ended, the one leading just plays on.)
            if (had == Role.FOLLOW || (had == Role.LEAD && (play != null || off))) { Log.d(TAG, "switched off"); withContext(Dispatchers.Main) { PlayerController.togglePlayPauseIfPlaying() } }
            return
        }
        if (ListenTogether.isGuest) { quietly { api.delete("devices/$uid/play/on/$me") }; return }
        val by = play.text("by"); val turn = play.int("turn")
        if (role == Role.NONE) {
            PlayerController.awaitReady()
            Log.d(TAG, "playing along, " + if (by == me) "leading" else "following")
            if (by == me) takeLead(turn) else { role = Role.FOLLOW; follower = Follower() }
        }
        if (role == Role.LEAD && by != me && (turn > myTurn || turn == myTurn && by > me)) { Log.d(TAG, "another device leads now"); role = Role.FOLLOW; lead = null; follower = Follower() }
        if (role == Role.FOLLOW && by == me) takeLead(turn)
        if (role == Role.LEAD) { leadOn(uid, by, turn, on); return }

        // The one leading has gone (closed, offline, switched off): the first of the rest carries on.
        val connected = System.currentTimeMillis() - heardAt < 40_000
        val first = on.firstOrNull { it != by && (it == me || isHere(it)) }
        if (connected && first == me && (by !in on || !isHere(by))) { takeOver(uid, turn, "the lead has gone"); return }
        follow(uid, play, turn)
    }

    private fun takeLead(turn: Int) { role = Role.LEAD; myTurn = turn; lead = Leading() }

    private suspend fun takeOver(uid: String, turn: Int, why: String) {
        Log.d(TAG, "leading now: $why")
        takeLead(turn + 1)
        leadOn(uid, me, myTurn, onDevices())
    }

    private suspend fun leadOn(uid: String, by: String, turn: Int, on: List<String>) {
        // Nobody left to lead: back to being just a player.
        if (System.currentTimeMillis() - heardAt < 40_000) on.filter { it != me && !isHere(it) }.forEach { quietly { api.delete("devices/$uid/play/on/$it") } }
        if (on == listOf(me)) { quietly { api.delete("devices/$uid/play") }; return }
        val l = lead ?: return
        val now = withContext(Dispatchers.Main) {
            val m = PlayerController.meta.value
            val at = serverNow(); val pos = PlayerController.heardAtMs()
            LeadNow(m.currentSong, pos ?: PlayerController.progress.value.positionMs, at, m.isPlaying && !m.isBuffering && pos != null, PlayerController.wantsToPlay)
        }
        val queue = PlayerController.meta.value.queue.take(QUEUE_LIMIT)
        val ids = queue.map { it.playId }
        val offset = now.positionMs - now.atMs
        if (!now.playing || l.songId != now.song?.playId || abs((l.steady.middle ?: offset) - offset) > 400) l.steady.reset()
        l.songId = now.song?.playId
        if (now.playing) l.steady.add(offset)
        val exact = if (now.playing) now.copy(positionMs = l.steady.middle!! + now.atMs) else now
        val last = l.sent
        val off = if (last == null) 0 else abs(exact.positionAt(exact.atMs) - last.positionAt(exact.atMs))
        val since = System.currentTimeMillis() - l.sentAt
        val changed = last == null || last.song?.playId != now.song?.playId || last.playing != now.playing || last.wants != now.wants || off > 400
            // Read off more exactly since: worth telling, but not over and over.
            || (now.playing && l.steady.count >= 6 && off > 20 && since > 2_000)
        val mineThere = by == me && turn == myTurn
        if (!changed && l.queue == ids && since < BEAT_MS && (mineThere || since < 2_000)) return
        val sent = quietly {
            api.patch("devices/$uid/play", buildJsonObject {
                put("by", me); put("turn", myTurn); put("now", write(exact))
                if (l.queue != ids || !mineThere) put("queue", json.encodeToString(songs, queue.map { it.copy(reason = null) }))
            })
        }
        if (sent) { l.sent = exact; l.queue = ids; l.sentAt = System.currentTimeMillis() } else delay(1_000)
    }

    private suspend fun follow(uid: String, play: JsonObject, turn: Int) {
        val now = (play["now"] as? JsonObject)?.let(::read) ?: return
        val raw = play.text("queue")
        if (raw != queueRaw) { queueRaw = raw; queueRead = runCatching { json.decodeFromString(songs, raw) }.getOrDefault(emptyList()) }
        val queue = queueRead.filterNot { it.playId == now.song?.playId }
        val act = withContext(Dispatchers.Main) {
            val m = PlayerController.meta.value
            val pos = PlayerController.heardAtMs(); val at = serverNow()
            val mine = MeNow(m.currentSong?.playId, pos, PlayerController.progress.value.durationMs, m.isPlaying && !m.isBuffering, PlayerController.wantsToPlay, m.isBuffering, m.queue.map { it.playId }, at)
            var act = follower.step(now, queue, mine, _trim.value)
            if (act is Act.Align) {
                val by = act.byMs
                act = follower.aligned(PlayerController.alignBy(by), now, mine, _trim.value)
                Log.d(TAG, "${by}ms behind" + if (act is Act.Seek) ", too far to ease into" else "")
            }
            if (act != Act.Nothing) Log.d(TAG, "${if (act is Act.Load) "load ${act.song.title}" else if (act is Act.SetQueue) "queue of ${act.songs.size}" else act} (at $pos, lead at ${now.positionAt(at)})")
            when (act) {
                Act.Nothing, is Act.Align, is Act.TakeOver -> Unit
                is Act.Load -> PlayerController.playSong(act.song, queue, autoFillQueue = false)
                Act.Next -> PlayerController.next()
                is Act.SetQueue -> PlayerController.setQueue(act.songs)
                Act.Play -> PlayerController.togglePlayPause()
                Act.Pause -> PlayerController.togglePlayPauseIfPlaying()
                is Act.Seek -> PlayerController.seekTo(act.toMs)
            }
            act
        }
        if (++ticks % 40 == 0) follower.behindMs?.let { Log.d(TAG, "in step, ${it}ms behind") }
        if (act is Act.TakeOver) takeOver(uid, turn, "you ${act.why} here")
    }

    // ---- as stored

    internal fun write(n: LeadNow): JsonObject = buildJsonObject {
        n.song?.let { put("song", json.encodeToString(Song.serializer(), it.copy(reason = null))) }
        put("pos", n.positionMs); put("at", n.atMs); put("playing", n.playing); put("wants", n.wants)
    }

    internal fun read(o: JsonObject) = LeadNow(
        runCatching { json.decodeFromString(Song.serializer(), o.text("song")) }.getOrNull(), o.long("pos") ?: 0, o.long("at") ?: 0,
        (o["playing"] as? JsonPrimitive)?.booleanOrNull == true, (o["wants"] as? JsonPrimitive)?.booleanOrNull == true,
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
