package com.daydreamin.app.data.cloud

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.Playlist
import com.daydreamin.app.data.recommend.SavedVibe
import com.daydreamin.app.platform.Log
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** The library on this device, as sync sees it. [update] must read, change and write in one step, so nothing you do meanwhile is lost. */
interface LocalLibrary {
    suspend fun read(): SyncedLibrary
    suspend fun update(change: (SyncedLibrary) -> SyncedLibrary): SyncedLibrary
}

/**
 * Keeps this device's library and the account's the same. Each kind of thing is one stored piece
 * (likes, history, vibes, and one per playlist), so changing a playlist sends that playlist only,
 * and checking for news costs a single read.
 */
class LibrarySync(private val api: CloudApi, private val local: LocalLibrary, private val file: File) {
    /** What the account held when we last looked, and which version of each piece that was. */
    @Serializable
    private data class Agreed(val uid: String, val library: SyncedLibrary = SyncedLibrary(), val versions: Map<String, String> = emptyMap(), val since: String? = null)

    fun forget() { file.delete() }
    /** Whether anything here still has to be sent. */
    suspend fun hasNews(uid: String): Boolean = local.read() != load(uid).library
    fun names(uid: String): Set<String> = load(uid).versions.keys

    /** One round: fetch what's new, bring it together with what's here, send the difference. */
    suspend fun sync(session: Session) {
        repeat(4) { attempt ->
            val before = load(session.uid)
            // (Beaten to it again: whatever keeps clashing, a look at everything finds it.)
            val news = api.changed(session, before.since.takeIf { attempt < 2 })
            // (The order of the playlists last, once they are all there.)
            val theirs = news.sortedBy { it.name == "order" }.fold(before.library) { lib, doc -> lib.with(doc) }
            val versions = before.versions + news.associate { it.name to it.updateTime }
            val since = (news.map { it.updateTime } + listOfNotNull(before.since)).maxWithOrNull(compareBy(::instant))
            val merged = local.update { mine -> merge(before.library, mine, theirs) }

            val now = merged.pieces(); val then = theirs.pieces()
            val writes = now.filter { (name, bytes) -> !bytes.contentEquals(then[name]) }.map { (name, bytes) -> CloudWrite(name, gzip(bytes), versions[name]) } +
                then.keys.filter { it !in now }.map { CloudWrite(it, null, versions[it]) }
            if (writes.isEmpty()) return save(Agreed(session.uid, merged, versions, since))
            writes.firstOrNull { (it.data?.size ?: 0) > MAX_PIECE }?.let { throw CloudException("TOO_BIG", "One of your playlists is too big to sync.") }
            try {
                // (A request can carry about 10 MB; each part is agreed on by itself.)
                var agreed = versions
                for (part in parts(writes)) agreed = agreed + part.map { it.name }.zip(api.commit(session, part))
                save(Agreed(session.uid, merged, agreed, since))
                Log.d("Sync", "got ${news.size}, sent ${writes.size}")
                return
            } catch (e: CloudException) {
                if (e.code !in CONFLICTS || attempt == 3) throw e
                Log.d("Sync", "another device was first; again")
            }
        }
    }

    private fun parts(writes: List<CloudWrite>): List<List<CloudWrite>> {
        val out = mutableListOf(mutableListOf<CloudWrite>()); var size = 0
        for (w in writes) {
            val s = (w.data?.size ?: 0) + 500
            if (out.last().isNotEmpty() && (size + s > 5_000_000 || out.last().size >= 200)) { out += mutableListOf<CloudWrite>(); size = 0 }
            out.last() += w; size += s
        }
        return out
    }

    // ---- pieces

    private fun SyncedLibrary.pieces(): Map<String, ByteArray> = buildMap {
        if (likes.isNotEmpty()) put("likes", bytes(songs, likes))
        if (history.isNotEmpty()) put("history", bytes(songs, history))
        if (vibes.isNotEmpty()) put("vibes", bytes(vibesOf, vibes))
        playlists.forEach { put(nameOf(it.id), bytes(Playlist.serializer(), it)) }
        if (playlists.isNotEmpty()) put("order", bytes(ids, playlists.map { it.id }))
    }

    private fun SyncedLibrary.with(doc: CloudDoc): SyncedLibrary {
        val text = doc.data?.let(::gunzip)
        fun <T> list(s: KSerializer<List<T>>): List<T> = if (text == null) emptyList() else json.decodeFromString(s, text)
        return when (doc.name) {
            "likes" -> copy(likes = list(songs))
            "history" -> copy(history = list(songs))
            "vibes" -> copy(vibes = list(vibesOf))
            "order" -> { val at = list(ids).withIndex().associate { it.value to it.index }; copy(playlists = playlists.sortedBy { at[it.id] ?: Int.MAX_VALUE }) }
            else -> {
                val p = text?.let { json.decodeFromString(Playlist.serializer(), it) }
                val i = playlists.indexOfFirst { nameOf(it.id) == doc.name }
                copy(playlists = when { p == null -> playlists.filterNot { nameOf(it.id) == doc.name }; i < 0 -> playlists + p; else -> playlists.toMutableList().apply { set(i, p) } })
            }
        }
    }

    private fun <T> bytes(s: KSerializer<T>, value: T) = json.encodeToString(s, value).toByteArray()

    private fun load(uid: String): Agreed =
        runCatching { json.decodeFromString<Agreed>(file.readText()) }.getOrNull()?.takeIf { it.uid == uid } ?: Agreed(uid)

    private fun save(agreed: Agreed) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(agreed))
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    companion object {
        private const val MAX_PIECE = 1_000_000
        private val CONFLICTS = setOf("FAILED_PRECONDITION", "ALREADY_EXISTS", "ABORTED", "NOT_FOUND")
        private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        private val songs = ListSerializer(Song.serializer())
        private val vibesOf = ListSerializer(SavedVibe.serializer())
        private val ids = ListSerializer(kotlinx.serialization.serializer<String>())
        /** A playlist's id can hold anything; a stored piece's name can't. */
        internal fun nameOf(id: String) = "p-" + MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
        private fun instant(s: String) = java.time.Instant.parse(s)
        private fun gzip(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
        private fun gunzip(b: ByteArray) = GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes() }.toString(Charsets.UTF_8)
    }
}
