package com.daydreamin.app.player

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.recommend.Recommender
import com.daydreamin.app.data.recommend.Seed
import com.daydreamin.app.data.recommend.Vibes
import com.daydreamin.app.data.recommend.capPerArtist
import com.daydreamin.app.data.repository.toSong
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** What this listening session has been like, for when Up Next runs out and has to carry it on. */
object SessionTaste {
    private val heard = ArrayDeque<Song>()
    private val skippedArtists = HashMap<String, Int>()

    @Synchronized fun started(song: Song) {
        heard.removeAll { it.playId == song.playId }
        heard.addLast(song)
        while (heard.size > 12) heard.removeFirst()
        Vibes.songStarted(song, PlayerController.meta.value.queue)
    }

    @Synchronized fun skipped(song: Song) {
        heard.removeAll { it.playId == song.playId }
        Vibes.songSkipped(song)
        val artist = Recommender.artistKey(song.artist)
        if (!Recommender.isLabel(artist)) skippedArtists[artist] = (skippedArtists[artist] ?: 0) + 1
    }

    /** The last few you let play, newest first. */
    @Synchronized internal fun recent(): List<Song> = heard.reversed()
    /** Skipped twice this session: enough of them for now. */
    @Synchronized internal fun unwanted(): Set<String> = skippedArtists.filterValues { it >= 2 }.keys.toSet()
}

/**
 * Up Next for [song] (whose YouTube video is [videoId]). One radio is good for its first few songs and
 * wanders after that, so this asks for a few and ranks them together: the song's own radio, and those
 * of two songs near its top by other artists. What they agree on is what really belongs with the
 * song, and rises. When [continuing] (a queue that ran out, rather than a song just picked), the
 * songs you let play before it have a say too, so a long session stays what you started.
 *
 * Leaves out what you've just heard and what you keep skipping. Shared by the Android and desktop players.
 */
suspend fun buildRadioQueue(song: Song, videoId: String, continuing: Boolean = false): List<Song> {
    // While a vibe is on, what follows is more of that vibe.
    Vibes.moreAfter(song)?.let { return it }
    val stats = TasteProfile.snapshot().values
    val recent = AppGraph.prefs.history.first().take(30).map { Recommender.titleKey(it.title) }
    val exclude = (recent + stats.filter { it.mostlySkipped }.map { Recommender.titleKey(it.song.title) } + Recommender.titleKey(song.title)).toSet()
    suspend fun radio(of: Song, id: String) = runCatching { YouTubeExtractorService.fetchRadioMix(id, of.title, of.artist, exclude) }
        .getOrDefault(emptyList()).map { it.toSong() }.filterNot { it.playId == song.playId }

    val own = radio(song, videoId)
    val artist = Recommender.artistKey(song.artist)
    val near = own.filter { !it.videoId.isNullOrBlank() && Recommender.artistKey(it.artist) != artist }.distinctBy { Recommender.artistKey(it.artist) }.take(2)
    val before = if (!continuing) emptyList() else SessionTaste.recent().filter { !it.videoId.isNullOrBlank() && it.playId != song.playId }.distinctBy { Recommender.artistKey(it.artist) }.take(2)
    val others = coroutineScope {
        (near.map { it to 0.55 } + before.map { it to 0.7 }).map { (s, weight) ->
            async { withTimeoutOrNull(8_000) { Seed(s, weight) to radio(s, s.videoId!!) } }
        }.awaitAll().filterNotNull().filter { it.second.isNotEmpty() }
    }
    val affinity = Recommender.artistAffinity(stats.associate { it.song.playId to (it.song to it.plays.toDouble()) })
    return Recommender.rank(listOf(Seed(song, 1.0) to own) + others, affinity, exclude, coldArtists = Recommender.coldArtists(stats) + SessionTaste.unwanted())
        .filterNot { it.playId == song.playId }
        .capPerArtist(3)
        .take(40)
}
