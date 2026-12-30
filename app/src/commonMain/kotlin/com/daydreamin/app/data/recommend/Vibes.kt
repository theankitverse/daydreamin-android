package com.daydreamin.app.data.recommend

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.platform.Log
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.player.SessionTaste
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** A vibe you made: what you asked for ([words], or [from] a song), how it's tuned, and its songs. */
@Serializable
data class SavedVibe(
    val id: String,
    val title: String,
    val words: String = "",
    /** The song it grew from, for a vibe made from a song rather than words. */
    val from: Song? = null,
    val blend: VibeBlend = VibeBlend.BALANCED,
    val mood: VibeMood? = null,
    val songs: List<Song> = emptyList(),
    /** Titles it has offered so far, so "different" and carrying on bring something else. */
    val offered: List<String> = emptyList(),
    /** Titles you skipped or took out: never in this vibe again. */
    val unwanted: Set<String> = emptySet(),
    val madeAtMs: Long = 0,
) {
    fun has(song: Song) = songs.any { it.playId == song.playId }
}

@Serializable
data class VibesState(val recent: List<SavedVibe> = emptyList(), val playingId: String? = null) {
    val playing: SavedVibe? get() = recent.firstOrNull { it.id == playingId }
}

/**
 * The vibes you've made, and the one playing. This is what ties Vibe to the rest of the app: the
 * player asks it what comes next while a vibe is on, skipping a song teaches it, tuning it changes
 * Up Next on the spot, and it's all still here after a restart.
 */
object Vibes {
    private const val KEEP = 20
    private const val MAX_SONGS = 150
    private const val MAX_OFFERED = 500
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val _state = MutableStateFlow(VibesState())
    val state: StateFlow<VibesState> = _state
    private var file: File? = null
    @Volatile private var loaded = false
    private var saving: Job? = null

    fun init(filesDir: File) {
        val f = File(filesDir, "vibes.json")
        file = f
        AppGraph.appScope.launch(Dispatchers.IO) {
            val kept = runCatching { f.takeIf { it.exists() }?.let { json.decodeFromString<VibesState>(it.readText()) } }
                .onFailure { Log.w("Vibe", "couldn't read vibes: ${it.message}") }.getOrNull()
            // Anything made in the moment this took comes first.
            if (kept != null) _state.update { now -> VibesState((now.recent + kept.recent).distinctBy { it.id }.take(KEEP), now.playingId ?: kept.playingId) }
            loaded = true
            save()
        }
    }

    /** Vibes made on your other devices, brought in by sync. */
    fun updateSynced(change: (List<SavedVibe>) -> List<SavedVibe>): List<SavedVibe> {
        _state.update { s -> s.copy(recent = change(s.recent)) }
        save()
        return _state.value.recent
    }
    val isLoaded: Boolean get() = loaded

    fun find(id: String?): SavedVibe? = _state.value.recent.firstOrNull { it.id == id }

    fun idFor(words: String, from: Song?) = if (from != null) "s:" + from.playId else "w:" + words.trim().lowercase().replace('|', ' ')

    /** Makes a vibe from [words] or [from] a song, and keeps it. Asking for the same thing again starts it afresh, minus what you've taken out of it. */
    suspend fun make(words: String, title: String = words, from: Song? = null, blend: VibeBlend = VibeBlend.BALANCED): SavedVibe {
        val id = idFor(words, from)
        val before = find(id)
        return fill(SavedVibe(id, title.trim().replaceFirstChar { it.uppercase() }, words.trim(), from, blend, before?.mood, unwanted = before?.unwanted.orEmpty()))
    }

    /** The same vibe tuned another way, or ([different]) with other songs. If it's playing, Up Next changes with it and the song that's on carries on. */
    suspend fun remake(vibe: SavedVibe, blend: VibeBlend = vibe.blend, mood: VibeMood? = vibe.mood, different: Boolean = false): SavedVibe =
        fill(vibe.copy(blend = blend, mood = mood, offered = if (different) vibe.offered else emptyList()))

    private suspend fun fill(asked: SavedVibe): SavedVibe {
        // Tuned while it plays: what you've already heard of it doesn't come round again.
        fun heard(): Set<String> {
            val now = find(asked.id)?.takeIf { it.id == _state.value.playingId } ?: return emptySet()
            val ahead = PlayerController.meta.value.queue.mapTo(HashSet()) { it.playId }
            return now.songs.filter { it.playId !in ahead }.mapTo(HashSet()) { Recommender.titleKey(it.title) }
        }
        val songs = VibeMaker.make(asked.words, asked.blend, mood = asked.mood, from = asked.from, avoid = asked.offered.toSet(), never = asked.unwanted + heard())

        val meta = PlayerController.meta.value
        val before = find(asked.id)
        val live = before != null && _state.value.playingId == asked.id && meta.currentSong?.let(before::has) == true
        val list = if (live) (listOfNotNull(meta.currentSong) + songs).distinctBy { it.playId } else songs
        val made = asked.copy(songs = list, offered = offeredAfter(asked, list), unwanted = asked.unwanted + before?.unwanted.orEmpty(), madeAtMs = System.currentTimeMillis())
        put(made, first = true)
        if (live) {
            // Songs you queued by hand stay, and stay first.
            val byHand = meta.queue.filterNot(before!!::has)
            PlayerController.setQueue((byHand + songs).distinctBy { it.playId }.filterNot { it.playId == meta.currentSong?.playId })
        }
        return made
    }

    fun play(vibe: SavedVibe, at: Int = 0, shuffled: Boolean = false) {
        if (vibe.songs.isEmpty()) return
        _state.update { it.copy(playingId = vibe.id) }
        save()
        if (shuffled) PlayerController.playFromList(vibe.songs.shuffled(), 0) else PlayerController.playFromList(vibe.songs, at)
    }

    /** "Not for this vibe": gone from it, from Up Next, and from every remake. */
    fun remove(vibe: SavedVibe, song: Song) {
        val playing = _state.value.playingId == vibe.id
        change(vibe.id) { it.copy(songs = it.songs.filterNot { s -> s.playId == song.playId }, unwanted = it.unwanted + Recommender.titleKey(song.title)) }
        if (playing) PlayerController.removeFromQueue(song)
    }

    fun forget(vibe: SavedVibe) {
        _state.update { s -> s.copy(recent = s.recent.filterNot { it.id == vibe.id }, playingId = s.playingId.takeIf { it != vibe.id }) }
        save()
    }

    // ---- what the player tells and asks

    /** A song started. Works out whether what's on is a vibe, however it was started (its page, a saved copy in your library, the car). */
    fun songStarted(song: Song, queue: List<Song>) {
        val s = _state.value
        val now = playingAfter(s, song, queue)
        if (now != s.playingId) { _state.update { it.copy(playingId = now) }; save() }
    }

    internal fun playingAfter(s: VibesState, song: Song, queue: List<Song>): String? {
        fun mostlyThis(v: SavedVibe) = queue.size >= 3 && v.has(song) && queue.count(v::has) >= queue.size * 0.8
        val current = s.playing
        if (current != null && mostlyThis(current)) return current.id
        s.recent.firstOrNull(::mostlyThis)?.let { return it.id }
        // One song of something else, queued in the middle, doesn't end it.
        return current?.takeIf { it.has(song) || queue.any(it::has) }?.id
    }

    fun songSkipped(song: Song) {
        val now = _state.value.playing?.takeIf { it.has(song) } ?: return
        change(now.id) { it.copy(unwanted = it.unwanted + Recommender.titleKey(song.title)) }
    }

    /** What follows [song] when Up Next has run out: more of the vibe that's playing. Null if none is, or there's no more to be had (then it's the song's radio, as ever). */
    suspend fun moreAfter(song: Song): List<Song>? {
        val vibe = _state.value.playing?.takeIf { it.has(song) } ?: return null
        val more = try {
            VibeMaker.make(vibe.words, vibe.blend, mood = vibe.mood, from = vibe.from, never = vibe.unwanted + vibe.offered + Recommender.titleKey(song.title), skippedArtists = SessionTaste.unwanted())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Vibe", "couldn't carry on '${vibe.title}': ${e.message}")
            return null
        }
        if (more.size < 5 || _state.value.playingId != vibe.id) return null
        change(vibe.id) { it.copy(songs = (it.songs + more).distinctBy { s -> s.playId }.takeLast(MAX_SONGS), offered = offeredAfter(it, more)) }
        Log.d("Vibe", "'${vibe.title}' carries on with ${more.size} more")
        return more
    }

    // ---- keeping

    private fun offeredAfter(vibe: SavedVibe, songs: List<Song>) = (vibe.offered + songs.map { Recommender.titleKey(it.title) }).distinct().takeLast(MAX_OFFERED)

    private fun put(vibe: SavedVibe, first: Boolean) {
        _state.update { s ->
            val others = s.recent.filterNot { it.id == vibe.id }
            // The one that's playing is never pushed out by newer ones.
            val list = if (first) listOf(vibe) + others else s.recent.map { if (it.id == vibe.id) vibe else it }
            s.copy(recent = list.filterIndexed { i, v -> i < KEEP || v.id == s.playingId })
        }
        save()
    }

    private fun change(id: String, how: (SavedVibe) -> SavedVibe) {
        _state.update { s -> s.copy(recent = s.recent.map { if (it.id == id) how(it) else it }) }
        save()
    }

    @Synchronized private fun save() {
        val target = file ?: return
        if (!loaded) return // (it's saved once the old ones are in)
        saving?.cancel()
        saving = AppGraph.appScope.launch(Dispatchers.IO) {
            delay(400)
            runCatching {
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeText(json.encodeToString(_state.value))
                if (!tmp.renameTo(target)) { target.delete(); tmp.renameTo(target) }
            }.onFailure { Log.w("Vibe", "couldn't save vibes: ${it.message}") }
        }
    }
}
