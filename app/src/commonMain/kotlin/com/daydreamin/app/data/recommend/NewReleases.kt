package com.daydreamin.app.data.recommend

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.Region
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.remote.ItunesSearchItem
import com.daydreamin.app.data.remote.NetworkModule
import com.daydreamin.app.data.taste.PlayStat
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class Release(val id: Long, val title: String, val artist: String, /** The artist you play, as you know them. */ val because: String, val cover: String, val songs: Int, val releasedAtMs: Long)

/** New songs and albums by the artists you play a lot. */
object NewReleases {
    private const val TAG = "NewReleases"
    private const val DAY = 86_400_000L
    private const val CHECK_EVERY = 20 * 60 * 60_000L
    private const val ARTISTS = 15
    /** Shown on Home for this long. */
    private const val SHOWN_FOR = 30 * DAY
    /** Worth a notification only while it's really new. */
    private const val NEWS_FOR = 10 * DAY

    @Serializable
    private data class Kept(val releases: List<Release> = emptyList(), val seen: Set<Long> = emptySet(), val checkedAtMs: Long = 0)

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private var kept = Kept()
    private val _releases = MutableStateFlow<List<Release>>(emptyList())
    val releases: StateFlow<List<Release>> = _releases
    /** Shows a system notification; each platform sets its own. */
    @Volatile var notify: ((title: String, text: String) -> Unit)? = null
    private val file get() = File(AppGraph.filesDir, "releases.json")

    fun init() {
        kept = runCatching { json.decodeFromString<Kept>(file.readText()) }.getOrDefault(Kept())
        _releases.value = kept.releases.current()
    }

    private fun List<Release>.current(now: Long = System.currentTimeMillis()) = filter { now - it.releasedAtMs < SHOWN_FOR }.sortedByDescending { it.releasedAtMs }

    suspend fun checkIfDue() = lock.withLock {
        val now = System.currentTimeMillis()
        if (now - kept.checkedAtMs < CHECK_EVERY) return@withLock
        val artists = favourites(TasteProfile.snapshot().values)
        if (artists.isEmpty()) return@withLock
        val found = ArrayList<Release>(); var failed = 0
        for (artist in artists) {
            try {
                found += pick(artist, NetworkModule.itunes.albums(artist, country = Region.country.lowercase()).results, now)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.d(TAG, "$artist: ${e.message}"); if (++failed >= 3) break }
            delay(3_300) // Apple allows about 20 a minute
        }
        if (failed > 0 && found.isEmpty()) return@withLock // offline: next time
        val first = kept.checkedAtMs == 0L
        val fresh = found.distinctBy { it.id }.filter { it.id !in kept.seen }
        val all = (fresh + kept.releases).distinctBy { it.id }.current(now)
        kept = Kept(all, kept.seen.filterTo(HashSet()) { true } + fresh.map { it.id }, now)
        _releases.value = all
        runCatching { file.writeText(json.encodeToString(kept)) }
        Log.d(TAG, "${artists.size} artists, ${fresh.size} new")
        // The first look only learns what's already out.
        val news = fresh.filter { now - it.releasedAtMs < NEWS_FOR }
        if (!first && news.isNotEmpty() && AppGraph.prefs.releaseAlerts.first()) message(news).let { (title, text) -> notify?.invoke(title, text) }
    }

    /** The songs on [release], in order. */
    suspend fun songs(release: Release): List<Song> =
        NetworkModule.itunes.lookup(release.id, country = Region.country.lowercase()).results.filter { it.trackId != 0L }.map { with(AppGraph.repository) { it.asSong() } }

    internal fun message(news: List<Release>): Pair<String, String> {
        val one = news.first()
        return if (news.size == 1) "New from ${one.because}" to one.title
        else "New from ${news.map { it.because }.distinct().take(3).joinToString(", ")}" to news.take(4).joinToString(", ") { it.title }
    }

    /** Artists you really play: several plays of theirs, and not just skipped through. */
    internal fun favourites(stats: Collection<PlayStat>): List<String> = stats.filter { it.song.artist.isNotBlank() }
        .groupBy { Recommender.artistKey(it.song.artist) }
        .filterKeys { it.isNotEmpty() && !Recommender.isLabel(it) }
        .mapValues { (_, all) -> all.sumOf { it.plays - it.skips } to Recommender.primaryArtist(all.maxBy { it.plays }.song.artist) }
        .values.filter { it.first >= 5 }.sortedByDescending { it.first }.take(ARTISTS).map { it.second }

    /** Old songs in a new wrapper, and leftovers: not something new to hear. */
    private val REPACKED = Regex("""\b(hits|best of|greatest|essentials?|collection|jukebox|mashup|non[- ]?stop|vocals only|a ?cappella|instrumentals?|karaoke|slowed|sped up|reverb|lo-?fi|8d|throwback|anniversary)\b""", RegexOption.IGNORE_CASE)

    /** Of what the store found for [artist], the recent releases they're really credited on. */
    internal fun pick(artist: String, found: List<ItunesSearchItem>, nowMs: Long): List<Release> {
        val key = Recommender.artistKey(artist)
        return found.mapNotNull { r ->
            val at = runCatching { java.time.Instant.parse(r.releaseDate).toEpochMilli() }.getOrNull() ?: return@mapNotNull null
            val credited = r.artistName.split(Regex("""\s*(?:,|&|\bfeat\.?|\bft\.?|\bx\b|\band\b)\s*""", RegexOption.IGNORE_CASE)).any { Recommender.artistKey(it) == key } || Recommender.artistKey(r.artistName) == key
            if (!credited || REPACKED.containsMatchIn(r.collectionName) || at > nowMs || nowMs - at > SHOWN_FOR || r.collectionId == 0L) return@mapNotNull null
            Release(r.collectionId, r.collectionName.removeSuffix(" - Single").removeSuffix(" - EP"), r.artistName, artist, r.artworkUrl100.replace("100x100bb", "600x600bb"), r.trackCount, at)
        }.distinctBy { it.title.lowercase() }.sortedByDescending { it.releasedAtMs }.take(3)
    }
}
