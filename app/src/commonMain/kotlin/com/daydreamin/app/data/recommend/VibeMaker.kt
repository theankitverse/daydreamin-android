package com.daydreamin.app.data.recommend

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.repository.SearchRanking
import com.daydreamin.app.data.repository.toSong
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.data.youtube.YtPlaylist
import com.daydreamin.app.data.youtube.YtTrack
import com.daydreamin.app.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.math.sqrt

/** How much of a vibe should be music you already know. */
enum class VibeBlend(val label: String) { FAMILIAR("Songs I know"), BALANCED("A bit of both"), FRESH("All new") }

/**
 * A playlist from a few words: "rainy night drive", "gym punjabi", "90s romantic".
 *
 * People have already made playlists for nearly every mood there is. This finds a handful that fit
 * the words, and builds from what they agree on: a song that several people independently chose for
 * "late night drive" belongs there, one that a single playlist happens to include probably doesn't.
 * Your own taste then settles the order, and what you skip stays out.
 */
object VibeMaker {
    private const val PLAYLISTS = 7

    /** Never empty: throws if nothing could be reached, or if nothing fits the words. */
    suspend fun make(words: String, blend: VibeBlend = VibeBlend.BALANCED, length: Int = 40, avoid: Set<String> = emptySet()): List<Song> = withContext(Dispatchers.IO) {
        val asked = words.trim().take(80)
        val stats = TasteProfile.snapshot().values
        val history = AppGraph.prefs.history.first()
        val liked = AppGraph.prefs.likedSongs.first()
        val affinity = Recommender.artistAffinity(Recommender.songScores(history, liked, TasteProfile.snapshot()))
        val known = (history + liked + stats.filter { it.plays > 0 }.map { it.song }).mapTo(HashSet()) { Recommender.titleKey(it.title) }
        val unwanted = stats.filter { it.mostlySkipped }.mapTo(HashSet()) { Recommender.titleKey(it.song.title) }
        val cold = Recommender.coldArtists(stats)

        var failure: Throwable? = null
        val queries = listOf(if (Regex("\\b(songs?|playlist|music|mix)\\b", RegexOption.IGNORE_CASE).containsMatchIn(asked)) asked else "$asked songs", "$asked playlist").distinct()
        val found = coroutineScope {
            queries.map { q -> async { withTimeoutOrNull(9_000) { try { YouTubeExtractorService.findPlaylists(q) } catch (e: CancellationException) { throw e } catch (e: Exception) { failure = e; emptyList() } }.orEmpty() } }.awaitAll()
        }
        val picked = choose(asked, found)
        val lists = coroutineScope {
            picked.map { p -> async { withTimeoutOrNull(9_000) { YouTubeExtractorService.fetchPlaylistTracks(p.url, limit = 100) }.orEmpty() } }.awaitAll()
        }.filter { it.size >= 5 }
        Log.d("Vibe", "'$asked': ${found.sumOf { it.size }} playlists found, ${lists.size} used, ${lists.sumOf { it.size }} songs")

        var songs = compose(lists, affinity, known, unwanted + avoid, cold, blend, length)
        // An unusual request can leave too few: relax "all new"/"songs I know" and what was shown before, then fall back on search.
        if (songs.size < 12) songs = (songs + compose(lists, affinity, known, unwanted, cold, VibeBlend.BALANCED, length)).distinctBy { Recommender.titleKey(it.title) }
        if (songs.size < 8) songs = (songs + AppGraph.repository.smartSearch(asked).getOrDefault(emptyList())).distinctBy { Recommender.titleKey(it.title) }.take(length)
        if (songs.isEmpty()) throw failure ?: IOException("nothing found for '$asked'")
        songs
    }

    /** The playlists whose names best fit [asked], from the most agreed-on searches first; no maker twice. */
    internal fun choose(asked: String, found: List<List<YtPlaylist>>): List<YtPlaylist> {
        val typed = SearchRanking.fold(asked).split(' ').filter { it.length > 2 && it !in EVERYDAY }
        return found.flatMap { list -> list.mapIndexed { i, p -> p to i } }
            .filter { (p, _) -> p.trackCount < 0 || p.trackCount in 8..2_000 }
            .groupBy { it.first.url.substringAfter("list=") }
            .map { (_, same) ->
                val (p, rank) = same.minBy { it.second }
                val name = SearchRanking.fold(p.title).split(' ')
                val fits = if (typed.isEmpty()) 1.0 else typed.count { w -> name.any { SearchRanking.similarity(w, it) > 0.8 || (w.length > 3 && it.startsWith(w)) } }.toDouble() / typed.size
                p to fits + 0.6 / (1 + rank / 3.0) + 0.2 * (same.size - 1)
            }
            .sortedByDescending { it.second }
            .distinctBy { (p, _) -> SearchRanking.fold(p.author).ifEmpty { p.url } + SearchRanking.fold(p.title).take(12) }
            .take(PLAYLISTS)
            .map { it.first }
    }
    private val EVERYDAY = setOf("the", "and", "for", "songs", "song", "playlist", "music", "mix", "some", "with", "best")

    /** What the playlists agree on, in your order. Pure: everything it needs is passed in. */
    internal fun compose(
        lists: List<List<YtTrack>>, affinity: Map<String, Double>, known: Set<String>, unwanted: Set<String>, cold: Set<String>, blend: VibeBlend, length: Int,
    ): List<Song> {
        class Entry(val song: Song, var score: Double = 0.0, var lists: Int = 0)
        val entries = LinkedHashMap<String, Entry>()
        for (list in lists) {
            val counted = HashSet<String>()
            list.forEachIndexed { i, track ->
                // Songs, not shorts, hour-long mixes, or videos taken down since.
                if (track.durationSeconds !in 60..600 || track.title.startsWith("[")) return@forEachIndexed
                val song = track.toSong()
                val key = Recommender.titleKey(song.title)
                if (key.length < 2 || key in unwanted || !counted.add(key)) return@forEachIndexed
                val e = entries.getOrPut(key) { Entry(song) }
                e.score += 1.0 / (1.0 + i / 25.0)
                e.lists++
            }
        }
        val most = affinity.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val ranked = entries.mapNotNull { (key, e) ->
            val artist = Recommender.artistKey(e.song.artist)
            if (artist in cold) return@mapNotNull null
            val yours = key in known
            if (blend == VibeBlend.FRESH && yours) return@mapNotNull null
            val love = sqrt(((affinity[artist] ?: 0.0) / most).coerceIn(0.0, 1.0))
            val taste = when (blend) {
                VibeBlend.FAMILIAR -> 1.6 * love + (if (yours) 1.4 else 0.0)
                VibeBlend.BALANCED -> 0.7 * love + (if (yours) 0.2 else 0.0)
                VibeBlend.FRESH -> 0.4 * love
            }
            e.song to e.score + 0.9 * (e.lists - 1) + taste - (if (Recommender.isLabel(artist)) 0.15 else 0.0)
        }.sortedByDescending { it.second }.map { it.first }
        return Recommender.spread(Recommender.distinctSongs(ranked.take(length * 3)).capPerArtist(3).take(length))
    }

    /** Ideas for right now, for the hour and the day. */
    fun ideas(hour: Int = java.time.LocalTime.now().hour, weekend: Boolean = java.time.LocalDate.now().dayOfWeek.value >= 6): List<String> {
        val now = when (hour) {
            in 5..10 -> listOf("Fresh morning", "Morning coffee acoustic", "Bhajan for a calm morning")
            in 11..15 -> listOf("Afternoon focus", "Bollywood throwback", "Work without distraction")
            in 16..19 -> listOf("Evening chai", "Gym punjabi", "Drive home sing along")
            in 20..23 -> listOf("Late night drive", "Slow and romantic", "Old school hip hop")
            else -> listOf("Can't sleep", "2am sad songs", "Soft lofi")
        }
        val day = if (weekend) listOf("House party", "Road trip") else listOf("Desk work beats", "Heartbreak")
        return now + day + listOf("90s bollywood romance", "Rainy day", "Punjabi bangers", "Indie discoveries")
    }
}
