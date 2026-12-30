package com.daydreamin.app.data.recommend

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.Region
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

/** Which way to lean a vibe: [words] are added to what's looked for; [typical] finds playlists that are nothing but that; [signs] in a playlist's name say it really leans that way. */
enum class VibeMood(val label: String, val words: String, internal val typical: String, internal val signs: Set<String>) {
    CALMER("Calmer", "slow", "slow soothing", setOf("slow", "soft", "calm", "chill", "peaceful", "soothing", "relaxing", "relax", "mellow", "acoustic", "unplugged", "soulful")),
    LIVELIER("More energy", "upbeat", "party dance", setOf("upbeat", "party", "dance", "energetic", "energy", "happy", "hype", "bass", "sing", "bangers", "groovy", "fun")),
}

/**
 * A playlist from a few words: "rainy night drive", "gym punjabi", "90s romantic".
 *
 * People have already made playlists for nearly every mood there is. This finds a handful that fit
 * the words, and builds from what they agree on: a song that several people independently chose for
 * "late night drive" belongs there, one that a single playlist happens to include probably doesn't.
 * Your own taste then settles the order, and what you skip stays out.
 */
object VibeMaker {
    private const val PLAYLISTS = 9

    /**
     * Never empty: throws if nothing could be reached, or if nothing fits the words. With [from], it
     * grows from that song's radio and its neighbours' instead of from words. [avoid]: titles to leave
     * out as long as there's enough else; [never]: titles that stay out whatever happens.
     */
    suspend fun make(
        words: String, blend: VibeBlend = VibeBlend.BALANCED, length: Int = 40, avoid: Set<String> = emptySet(),
        mood: VibeMood? = null, from: Song? = null, never: Set<String> = emptySet(), skippedArtists: Set<String> = emptySet(),
    ): List<Song> = withContext(Dispatchers.IO) {
        val asked = words.trim().take(80)
        val stats = TasteProfile.snapshot().values
        val history = AppGraph.prefs.history.first()
        val liked = AppGraph.prefs.likedSongs.first()
        val affinity = Recommender.artistAffinity(Recommender.songScores(history, liked, TasteProfile.snapshot()))
        val known = (history + liked + stats.filter { it.plays > 0 }.map { it.song }).mapTo(HashSet()) { Recommender.titleKey(it.title) }
        val unwanted = stats.filter { it.mostlySkipped }.mapTo(HashSet()) { Recommender.titleKey(it.song.title) } + never
        val cold = Recommender.coldArtists(stats) + skippedArtists

        // Your music, and the music around it: what Home has worked out for you.
        val home = AppGraph.homeFeedOrNull?.takeIf { !it.isPopular }?.let { f -> f.topPicks + f.shelves.flatMap { it.songs } }.orEmpty()
        val around = home.mapTo(HashSet()) { Recommender.artistKey(it.artist) }.filterNotTo(HashSet()) { it.isBlank() || Recommender.isLabel(it) }
        val closeBy = known + home.map { Recommender.titleKey(it.title) }

        // (Looked up alongside everything else, so leaning a vibe takes no longer than making it.)
        val leans = mood?.let { async { leaning(it, if (from != null) from.title else asked) } }

        if (from != null) {
            val key = Recommender.titleKey(from.title)
            val own = radiosFrom(from, turn = avoid.size + never.size) { leans?.await() }
            val lean = leans?.await()
            // Radios stay close to the song's own mood. Leaning away from it takes songs that do lean that way, by artists from around it or that you listen to.
            val company = own.flatten().mapTo(HashSet()) { Recommender.artistKey(it.toSong().artist) } + affinity.keys + around
            val leaning = lean?.towards.orEmpty().map { l -> l.filter { t -> Recommender.artistKey(t.toSong().artist).let { it in company && !Recommender.isLabel(it) } } }.filter { it.isNotEmpty() }
            val radios = own + leaning
            var songs = compose(radios, affinity, known, unwanted + avoid + key, cold, blend, length, around = around, lean = lean)
            if (songs.size < ENOUGH) songs = topUp(songs, compose(radios, affinity, known, unwanted + key, cold, VibeBlend.BALANCED, length, around = around, lean = lean))
            if (songs.isEmpty()) throw IOException("nothing found like '${from.title}'")
            // The song itself leads, the first time round.
            return@withContext if (key in avoid || key in never) songs else listOf(from) + songs
        }

        // Leaning one way: playlists for that count most, and the plain ones keep it on the subject.
        val wants = if (mood == null) listOf(asked to 1.0) else listOf("$asked ${mood.words}" to 1.0, asked to 0.6)
        // Music to study or sleep to isn't your favourites: there, only what fits counts.
        val background = isBackground(asked)
        val love = if (background) emptyMap() else affinity
        val nearby = if (background) emptySet() else around
        /** A playlist with your kind of music in it says more about what you mean by these words. */
        fun yours(list: List<YtTrack>): Double {
            if (closeBy.isEmpty() || background) return 1.0
            val hits = list.map { it.toSong() }.count { s -> Recommender.artistKey(s.artist).let { it in affinity || it in around } || Recommender.titleKey(s.title) in closeBy }
            return 0.45 + (4.0 * hits / list.size).coerceAtMost(1.1)
        }
        val lists = mutableListOf<List<YtTrack>>()
        val weights = mutableListOf<Double>()
        var failure: Throwable? = null
        var songs = emptyList<Song>()
        var lean: Lean? = null
        // The best-fitting playlists first; more of them only once those have given what they have.
        for (round in 0..2) {
            coroutineScope { wants.map { (q, weight) -> async { playlistsFor(q, round) to weight } }.awaitAll() }.forEach { (got, weight) ->
                got.second?.let { failure = it }
                got.first.forEach { (name, list) ->
                    lists += list
                    val leans = mood == null || SearchRanking.fold(name).split(' ').any { it in mood.signs }
                    // A playlist that only came up in the search, without the words in its name, is a guess.
                    weights += weight * yours(list) * (0.2 + 0.8 * fits(asked, name)) * (if (leans) 1.0 else 0.4) * (if (opposes(asked, name)) 0.3 else 1.0)
                }
            }
            lean = leans?.await()
            songs = compose(lists, love, known, unwanted + avoid, cold, blend, length, weights, nearby, lean)
            if (songs.size >= 25) break
        }
        // Names of playlists only say so much. The songs they agree on most, by different artists, know better
        // what goes with them: their radios have a say too, and bring in what the playlists missed.
        // (Picked for how well they fit, before your taste has its say.)
        val anchors = compose(lists, emptyMap(), emptySet(), unwanted + avoid, cold, VibeBlend.BALANCED, 12, weights, lean = lean).filter { !it.videoId.isNullOrBlank() }.distinctBy { Recommender.artistKey(it.artist) }.take(4)
        val radios = coroutineScope { anchors.map { s -> async { withTimeoutOrNull(6_000) { YouTubeExtractorService.fetchRadioMix(s.videoId!!, s.title) }.orEmpty() } }.awaitAll() }.filter { it.size >= 5 }
        if (radios.isNotEmpty()) {
            lists += radios; radios.mapTo(weights) { 0.6 * yours(it) }
            songs = compose(lists, love, known, unwanted + avoid, cold, blend, length, weights, nearby, lean)
        }
        // An unusual request can leave too few: relax "all new"/"songs I know" and what was shown before, then fall back on search.
        if (songs.size < ENOUGH) songs = topUp(songs, compose(lists, love, known, unwanted, cold, VibeBlend.BALANCED, length, weights, nearby, lean))
        if (songs.size < 8) songs = topUp(songs, AppGraph.repository.smartSearch(asked).getOrDefault(emptyList()).filter { Recommender.titleKey(it.title) !in never })
        if (songs.isEmpty()) throw failure ?: IOException("nothing found for '$asked'")
        songs
    }
    private const val ENOUGH = 15
    private val BACKGROUND = setOf("study", "studying", "focus", "concentration", "reading", "coding", "sleep", "sleeping", "meditation", "yoga", "spa", "ambient")
    private fun isBackground(asked: String) = SearchRanking.fold(asked).split(' ').any { it in BACKGROUND }
    /** "Upbeat car songs" for someone after something chill, or the other way round. */
    private fun opposes(asked: String, name: String): Boolean {
        val typed = SearchRanking.fold(asked).split(' ').toSet(); val said = SearchRanking.fold(name).split(' ').toSet()
        fun has(words: Set<String>, mood: VibeMood) = words.any { it in mood.signs }
        return VibeMood.entries.any { one -> val other = VibeMood.entries.first { it != one }; has(typed, one) && !has(typed, other) && has(said, other) && !has(said, one) }
    }
    private fun topUp(songs: List<Song>, others: List<Song>) = (songs + others).distinctBy { Recommender.titleKey(it.title) }.take(maxOf(songs.size, ENOUGH))

    /** Which way songs lean: how often playlists that are all [mood] have them or their artist, against playlists that are all the opposite. */
    internal class Lean(val towards: List<List<YtTrack>>, away: List<List<YtTrack>>) {
        private fun count(lists: List<List<YtTrack>>, key: (Song) -> String) = lists.flatMap { l -> l.mapTo(HashSet()) { key(it.toSong()) } }.groupingBy { it }.eachCount()
        private val songsFor = count(towards) { Recommender.titleKey(it.title) }
        private val songsAgainst = count(away) { Recommender.titleKey(it.title) }
        private val artistsFor = count(towards) { Recommender.artistKey(it.artist) }
        private val artistsAgainst = count(away) { Recommender.artistKey(it.artist) }
        fun of(titleKey: String, artistKey: String): Double {
            val song = ((songsFor[titleKey] ?: 0) - (songsAgainst[titleKey] ?: 0)).coerceIn(-2, 2)
            val f = artistsFor[artistKey] ?: 0; val a = artistsAgainst[artistKey] ?: 0
            val artist = if (f + a == 0 || Recommender.isLabel(artistKey)) 0.0 else (f - a).toDouble() / (f + a + 1)
            return 1.3 * song + 0.9 * artist
        }
    }
    private suspend fun leaning(mood: VibeMood, asked: String): Lean = coroutineScope {
        // In the language that was asked for, if one was ("gym punjabi" -> "party dance punjabi").
        val scene = SearchRanking.fold(asked).split(' ').firstOrNull { it in SCENES }?.let { " $it" }.orEmpty()
        val (towards, away) = listOf(mood, VibeMood.entries.first { it != mood }).map { m -> async { playlistsFor(m.typical + scene, 0).first.map { it.second } } }.awaitAll()
        Lean(towards, away)
    }

    /** [song]'s radio and those of four of its neighbours, by different artists; [turn] picks other neighbours next time. */
    private suspend fun radiosFrom(song: Song, turn: Int, leaning: suspend () -> Lean?): List<List<YtTrack>> = coroutineScope {
        val id = song.videoId?.takeIf { it.isNotBlank() } ?: AppGraph.repository.resolveStream(song).getOrThrow().videoId
        val own = YouTubeExtractorService.fetchRadioMix(id, song.title, song.artist)
        val artist = Recommender.artistKey(song.artist)
        val lean = leaning()
        val near = own.filter { Recommender.artistKey(it.toSong().artist) != artist }.distinctBy { Recommender.artistKey(it.toSong().artist) }
            .let { all -> if (lean == null) all else all.sortedByDescending { t -> t.toSong().let { lean.of(Recommender.titleKey(it.title), Recommender.artistKey(it.artist)) } } }
        val at = if (near.size <= 4) 0 else turn / 10 % (near.size - 3)
        listOf(own) + near.drop(at).take(4).map { t ->
            async { withTimeoutOrNull(9_000) { val s = t.toSong(); YouTubeExtractorService.fetchRadioMix(s.videoId.orEmpty(), s.title, s.artist) }.orEmpty() }
        }.awaitAll()
    }

    /** The playlists behind the last few requests: tuning a vibe or asking for different songs doesn't look for them again. */
    private class Found(val atMs: Long, val playlists: List<YtPlaylist>, val tracks: java.util.concurrent.ConcurrentHashMap<String, List<YtTrack>> = java.util.concurrent.ConcurrentHashMap())
    private val recentlyFound = object : LinkedHashMap<String, Found>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Found>) = size > 12
    }

    /** The songs of the [round]th handful of playlists for [asked] (and what went wrong, if something did). */
    private suspend fun playlistsFor(asked: String, round: Int): Pair<List<Pair<String, List<YtTrack>>>, Throwable?> {
        val cacheKey = asked.lowercase()
        var failure: Throwable? = null
        val found = synchronized(recentlyFound) { recentlyFound[cacheKey] }?.takeIf { System.currentTimeMillis() - it.atMs < 45 * 60_000L } ?: run {
            suspend fun look(q: String) = withTimeoutOrNull(9_000) { try { YouTubeExtractorService.findPlaylists(q) } catch (e: CancellationException) { throw e } catch (e: Exception) { failure = e; emptyList() } }.orEmpty()
            // "Rainy night drive" means other songs in Mumbai than in Madrid: look for it in the language around you too, unless you've named one.
            val local = LOCAL[Region.country]?.takeIf { !isBackground(asked) && SearchRanking.fold(asked).split(' ').none { w -> w in SCENES } }
            val (plain, nearby) = coroutineScope {
                val plain = listOf(if (Regex("\\b(songs?|playlist|music|mix)\\b", RegexOption.IGNORE_CASE).containsMatchIn(asked)) asked else "$asked songs", "$asked playlist").distinct().map { q -> async { look(q) } }
                val nearby = listOfNotNull(local).map { async { look("$asked $it songs") } }
                plain.awaitAll() to nearby.awaitAll()
            }
            val near = choose("$asked ${local.orEmpty()}", nearby)
            val anywhere = choose(asked, plain).filter { p -> near.none { it.url.substringAfter("list=") == p.url.substringAfter("list=") } }
            // Taken in turns, so every round has both.
            val both = if (near.isEmpty()) anywhere else (0 until maxOf(near.size, anywhere.size)).flatMap { listOfNotNull(near.getOrNull(it), anywhere.getOrNull(it)) }
            Found(System.currentTimeMillis(), both).also { if (both.size >= 3) synchronized(recentlyFound) { recentlyFound[cacheKey] = it } }
        }
        val some = found.playlists.drop(round * PLAYLISTS).take(PLAYLISTS)
        val lists = coroutineScope {
            some.map { p ->
                async { p.title to (found.tracks[p.url] ?: withTimeoutOrNull(9_000) { YouTubeExtractorService.fetchPlaylistTracks(p.url, limit = 100) }.orEmpty().also { if (it.isNotEmpty()) found.tracks[p.url] = it }) }
            }.awaitAll()
        }.filter { it.second.size >= 5 }
        Log.d("Vibe", "'$asked' round $round: ${some.map { it.title }}, ${lists.sumOf { it.second.size }} songs")
        return lists to failure
    }

    /** What people call the music of where you are, when they name a playlist. */
    private val LOCAL = mapOf(
        "IN" to "hindi", "PK" to "urdu", "BD" to "bangla", "NP" to "nepali", "LK" to "sinhala", "KR" to "korean", "JP" to "japanese", "CN" to "chinese", "TW" to "mandarin", "TH" to "thai", "VN" to "vietnamese",
        "ID" to "indonesia", "PH" to "opm", "TR" to "turkish", "IR" to "persian", "SA" to "arabic", "AE" to "arabic", "EG" to "arabic", "MA" to "arabic", "BR" to "brasil", "PT" to "portugues", "ES" to "español", "MX" to "español",
        "AR" to "español", "CO" to "español", "CL" to "español", "PE" to "español", "FR" to "francais", "DE" to "deutsch", "IT" to "italiano", "PL" to "polskie", "RU" to "russian", "UA" to "ukrainian", "NG" to "afrobeats", "GH" to "afrobeats",
    )
    /** Words that already say which language or scene you want. */
    private val SCENES = LOCAL.values.mapTo(HashSet()) { SearchRanking.fold(it) } + setOf(
        "english", "punjabi", "bollywood", "tamil", "telugu", "malayalam", "kannada", "marathi", "bengali", "gujarati", "bhojpuri", "haryanvi", "desi", "indian", "sufi", "ghazal", "qawwali", "bhajan", "devotional", "kirtan",
        "kpop", "jpop", "latin", "spanish", "french", "german", "italian", "portuguese", "western", "american", "british", "african", "anime", "classical", "jazz", "techno", "edm", "metal", "rock", "country", "hollywood",
    )

    /** How many of the words [asked] for are in a playlist's [name], from 0 to 1. */
    private fun fits(asked: String, name: String): Double {
        val typed = SearchRanking.fold(asked).split(' ').filter { it.length > 2 && it !in EVERYDAY }
        val said = SearchRanking.fold(name).split(' ')
        return if (typed.isEmpty()) 1.0 else typed.count { w -> said.any { SearchRanking.similarity(w, it) > 0.8 || (w.length > 3 && it.startsWith(w)) } }.toDouble() / typed.size
    }

    /** The playlists whose names best fit [asked], from the most agreed-on searches first; no maker twice. */
    internal fun choose(asked: String, found: List<List<YtPlaylist>>): List<YtPlaylist> {
        return found.flatMap { list -> list.mapIndexed { i, p -> p to i } }
            .filter { (p, _) -> p.trackCount < 0 || p.trackCount in 8..2_000 }
            .groupBy { it.first.url.substringAfter("list=") }
            .map { (_, same) ->
                val (p, rank) = same.minBy { it.second }
                val name = SearchRanking.fold(p.title).split(' ')
                // "Slowed + reverb", "jazz": something else than the words asked for, unless they did ask.
                val another = name.count { it in VARIANTS && it !in SearchRanking.fold(asked).split(' ') }
                p to fits(asked, p.title) + 0.6 / (1 + rank / 3.0) + 0.2 * (same.size - 1) - 0.5 * minOf(if (isBackground(asked)) 0 else another, 2) - (if (opposes(asked, p.title)) 0.5 else 0.0)
            }
            .sortedByDescending { it.second }
            .distinctBy { (p, _) -> SearchRanking.fold(p.author).ifEmpty { p.url } + SearchRanking.fold(p.title).take(12) }
            .take(PLAYLISTS * 3)
            .map { it.first }
    }
    private val VARIANTS = setOf("slowed", "reverb", "lofi", "remix", "remixes", "jazz", "phonk", "instrumental", "piano", "nonstop", "sleep", "sleeping", "kids", "jukebox", "mashup", "sinhala", "ambience", "sounds")
    private val EVERYDAY = setOf("the", "and", "for", "songs", "song", "playlist", "music", "mix", "some", "with", "best")

    /** What the playlists agree on, in your order. [weights]: how much each playlist's word counts. Pure: everything it needs is passed in. */
    internal fun compose(
        lists: List<List<YtTrack>>, affinity: Map<String, Double>, known: Set<String>, unwanted: Set<String>, cold: Set<String>, blend: VibeBlend, length: Int, weights: List<Double> = emptyList(), around: Set<String> = emptySet(), lean: Lean? = null,
    ): List<Song> {
        class Entry(var song: Song, var own: Boolean, var score: Double = 0.0, var said: Double = 0.0, var loudest: Double = 0.0)
        val entries = LinkedHashMap<String, Entry>()
        val songs = lists.map { list -> list.filter { it.durationSeconds in 60..600 && !it.title.startsWith("[") && !NOT_A_SONG.containsMatchIn(it.title) }.map { it.toSong() } }
        val artists = songs.flatten().mapTo(HashSet()) { Recommender.artistKey(it.artist) }
        // Someone's playlist of mostly themselves, named after a mood to be found: they get no say in what fits it.
        val inLists = songs.flatMap { l -> l.mapTo(HashSet()) { Recommender.artistKey(it.artist) } }.groupingBy { it }.eachCount()
        songs.forEachIndexed { which, list ->
            val weight = weights.getOrElse(which) { 1.0 }
            val here = list.groupingBy { Recommender.artistKey(it.artist) }.eachCount()
            val counted = HashSet<String>()
            list.forEachIndexed { i, song ->
                val artist = Recommender.artistKey(song.artist)
                val selfMade = here.getValue(artist) >= 3 && inLists[artist] == 1 && lists.size > 2 && artist !in affinity && !Recommender.isLabel(artist)
                // "The Marías - No One Noticed" uploaded by someone else is still that song: it counts for it, under its real name.
                val named = DASH.find(song.title)?.let { m ->
                    val (one, two) = m.destructured
                    when { Recommender.artistKey(one) in artists -> two to one; one.length > 3 && two.length < 40 && Recommender.artistKey(two) in artists -> one to two; else -> null }
                }
                val shown = if (named != null) song.copy(title = named.first.trim(), artist = named.second.trim()) else song
                val key = Recommender.titleKey(shown.title)
                if (key.length < 3 || key in unwanted || !counted.add(key)) return@forEachIndexed
                val own = named == null && !DASH.containsMatchIn(song.title)
                val e = entries.getOrPut(key) { Entry(shown, own) }
                if (own && !e.own) { e.song = shown; e.own = true }
                e.score += weight * (if (selfMade) 0.15 else 1.0) / (1.0 + i / 25.0)
                e.said += weight
                e.loudest = maxOf(e.loudest, weight)
            }
        }
        val most = affinity.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val ranked = entries.mapNotNull { (key, e) ->
            val artist = Recommender.artistKey(e.song.artist)
            if (artist in cold) return@mapNotNull null
            val yours = key in known
            if (blend == VibeBlend.FRESH && yours) return@mapNotNull null
            val love = maxOf(sqrt(((affinity[artist] ?: 0.0) / most).coerceIn(0.0, 1.0)), if (artist in around) 0.4 else 0.0)
            val taste = when (blend) {
                VibeBlend.FAMILIAR -> 1.6 * love + (if (yours) 1.4 else 0.0)
                VibeBlend.BALANCED -> 0.7 * love + (if (yours) 0.2 else 0.0)
                VibeBlend.FRESH -> 0.4 * love
            }
            e.song to e.score + 0.9 * (e.said - e.loudest) + taste + (lean?.of(key, artist) ?: 0.0) - (if (Recommender.isLabel(artist)) 0.15 else 0.0) - (if (e.own) 0.0 else 0.4) -
                // One playlist's word for someone nobody else has: could be anything.
                (if (e.said == e.loudest && inLists[artist] == 1 && artist !in around && artist !in affinity) 0.35 else 0.0)
        }.sortedByDescending { it.second }.map { it.first }
        return Recommender.spread(Recommender.distinctSongs(ranked.take(length * 3)).capPerArtist(3).take(length))
    }

    private val DASH = Regex("^(.{2,60}?)\\s+[-–—]\\s+(.{2,})$")
    /** Uploads that aren't the song itself. */
    private val NOT_A_SONG = Regex("\\b(slowed|sped up|nightcore|8d|pov|karaoke|cover|teaser|trailer|jukebox|whatsapp|status|reaction|full album|playlist|mashup)\\b", RegexOption.IGNORE_CASE)

    private val MOMENTS = setOf(
        "drive", "night", "rain", "rainy", "monsoon", "gym", "workout", "running", "study", "studying", "focus", "work", "sleep", "sleeping", "party", "dance", "romantic", "romance",
        "sad", "happy", "chill", "relax", "relaxing", "calm", "peaceful", "morning", "evening", "sunset", "roadtrip", "trip", "travel", "breakup", "heartbreak", "meditation", "yoga",
        "vibe", "vibes", "mood", "playlist", "wedding", "chai", "coffee", "cooking", "cleaning", "dinner", "beach", "summer", "winter", "diwali", "holi", "garba", "navratri", "christmas",
        "bangers", "beats", "throwback", "60s", "70s", "80s", "90s", "2000s", "nostalgia", "energetic", "motivation", "soulful", "acoustic",
    )

    /** Whether something typed into Search reads like a mood or a moment ("rainy night drive") rather than a song. */
    fun soundsLikeVibe(typed: String): Boolean {
        val words = SearchRanking.fold(typed).split(' ').filter { it.isNotBlank() }
        return words.size in 2..8 && words.any { it in MOMENTS }
    }

    /** An idea of your own: an artist you love, for this time of day. Null until there's listening to go on. */
    suspend fun ideaForYou(hour: Int = java.time.LocalTime.now().hour): String? {
        val scores = Recommender.songScores(AppGraph.prefs.history.first(), AppGraph.prefs.likedSongs.first(), TasteProfile.snapshot())
        val day = java.time.LocalDate.now().toEpochDay()
        val love = Recommender.artistAffinity(scores)
        val artists = scores.values.map { Recommender.primaryArtist(it.first.artist) }.filter { it.length in 3..24 }.distinctBy(Recommender::artistKey)
            .sortedByDescending { love[Recommender.artistKey(it)] ?: 0.0 }.take(5).filter { Recommender.artistKey(it) in love }
        if (artists.isEmpty()) return null
        val moment = when (hour) { in 5..10 -> "morning"; in 11..16 -> "chill"; in 17..20 -> "evening"; else -> "late night" }
        return artists[Math.floorMod(day, artists.size.toLong()).toInt()] + " " + moment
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
