package com.daydreamin.app.data.recommend

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.taste.PlayStat
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import kotlin.math.exp
import kotlin.math.ln

/** A song your recommendations grow from, and how strongly it speaks for your taste (0..1]. */
internal data class Seed(val song: Song, val weight: Double)

/**
 * The taste side of recommendations — pure functions over what's already on the device, no
 * network. [HomeFeedRepository] does the fetching; this decides what the results mean.
 *
 * Signals, strongest first: liking a song, playing it a lot, playing it recently. Skipping a
 * song within its first seconds, repeatedly, counts against it (and a little against its artist).
 */
internal object Recommender {

    /** Record labels upload under their own name — "More from T-Series" isn't a real artist shelf. */
    private val LABEL_CHANNELS = setOf(
        "tseries", "zeemusiccompany", "sonymusicindia", "saregama", "saregamamusic", "tipsofficial",
        "tipsmusic", "speedrecords", "desimusicfactory", "yrf", "erosnow", "venusmusic", "shemaroo",
        "whitehillmusic", "timesmusic", "universalmusicindia", "wormusic", "lahari", "adityamusic",
        "hybelabels", "smtown", "jypentertainment", "ygentertainment", "1thek", "stonemusicentertainment",
        "tseriesbhaktisagar", "zeemusic", "sonymusic", "universalmusic", "warnermusic", "atlanticrecords",
        // "Music"/"Records" gets trimmed off channel names, so labels also appear without it:
        "zee", "sony", "tips", "speed", "times", "universal", "warner", "atlantic", "saregama",
        "dharmaproductions", "dharma", "intense", "rhythmboyzentertainment", "rhythmboyz", "geetmp3", "humblemusic", "gemtunes", "playdmfofficial", "playdmf", "vyrloriginals", "vyrl",
        "7clouds", "lyricalvideos", "unknown", "variousartists", "yashrajfilms", "tserieshamaarbhojpuri", "ishtar", "ultrabollywood", "goldminesbollywood", "netflixindia",
    )

    /** Every song you've shown any interest in, scored. */
    fun songScores(history: List<Song>, liked: List<Song>, stats: Map<String, PlayStat>, nowMs: Long = System.currentTimeMillis()): Map<String, Pair<Song, Double>> {
        val scores = HashMap<String, Pair<Song, Double>>()
        fun add(song: Song, amount: Double) {
            val id = song.playId.ifBlank { return }
            val (known, score) = scores[id] ?: (song to 0.0)
            // Keep whichever copy of the song knows its YouTube video.
            val best = if (known.videoId.isNullOrBlank() && !song.videoId.isNullOrBlank()) song else known
            scores[id] = best to (score + amount)
        }
        // Recent plays: the most recent weigh most, fading over a few dozen songs.
        history.forEachIndexed { i, s -> add(s, exp(-i / 30.0)) }
        // Likes: a strong, lasting signal — newer likes a little stronger (new ones are appended last).
        liked.forEachIndexed { i, s -> add(s, 1.2 + 0.8 * exp(-(liked.size - 1 - i) / 25.0)) }
        // Repeat plays, fading over a few weeks; early skips against.
        stats.values.forEach { st ->
            val song = if (st.song.videoId.isNullOrBlank() && st.videoId != null) st.song.copy(videoId = st.videoId) else st.song
            val daysAgo = ((nowMs - st.lastPlayedAtMs).coerceAtLeast(0)) / 86_400_000.0
            // A song you once played over and over stays a favourite, at a lower level, when you've been away from it.
            add(song, 0.6 * ln(1.0 + st.plays) * (0.35 + 0.65 * exp(-daysAgo / 21.0)))
            if (st.mostlySkipped) add(song, -3.0)
        }
        return scores
    }

    /**
     * The songs a mix grows from: what you've been into lately, and the artists you keep coming back
     * to, so an afternoon of one kind of music doesn't push out everything else you love. One song per
     * artist, a label's channel is nobody's favourite artist, and which of an artist's songs leads
     * changes from day to day ([day]), so the mix does too.
     */
    fun seeds(scores: Map<String, Pair<Song, Double>>, max: Int = MAX_SEEDS, day: Long = System.currentTimeMillis() / 86_400_000L): List<Seed> {
        val ranked = scores.values.filter { it.second > 0.3 }.sortedByDescending { it.second }
        if (ranked.isEmpty()) return emptyList()
        val byArtist = ranked.groupBy { artistKey(it.first.artist) }
        val favourites = byArtist.filterKeys { it.isNotBlank() && !isLabel(it) }
            .mapValues { (_, songs) -> songs.sumOf { it.second } }
            .entries.sortedByDescending { it.value }
        val picked = LinkedHashMap<String, Pair<Song, Double>>()
        // Half from the artists you play most, over everything on record…
        for ((artist, love) in favourites.take((max + 1) / 2)) {
            val songs = byArtist.getValue(artist).take(4)
            picked[artist] = songs[Math.floorMod(day + artist.hashCode(), songs.size.toLong()).toInt()].first to love
        }
        // …and the rest from the songs that are strongest right now.
        for ((song, score) in ranked) {
            if (picked.size >= max) break
            val artist = artistKey(song.artist)
            if (artist in picked) continue
            picked[if (isLabel(artist)) "label:" + titleKey(song.title) else artist] = song to score
        }
        val top = picked.values.maxOf { it.second }
        return picked.values.map { (song, score) -> Seed(song, kotlin.math.sqrt(score / top).coerceIn(0.35, 1.0)) }
    }
    const val MAX_SEEDS = 8

    /** How much you like each artist (normalized key -> score). */
    fun artistAffinity(scores: Map<String, Pair<Song, Double>>): Map<String, Double> {
        val out = HashMap<String, Double>()
        scores.values.forEach { (song, score) ->
            val key = artistKey(song.artist)
            if (key.isNotBlank() && !isLabel(key)) out[key] = (out[key] ?: 0.0) + score
        }
        return out.filterValues { it > 0 }
    }

    /**
     * Merges several radio mixes into one ranking. What counts, most first: turning up in more than one
     * of them (songs your different favourites agree on), sitting near the top of one grown from
     * something you love, and being by an artist you play. Artists you skip and songs already offered
     * last time ([shown]) that you passed over give way to something else.
     */
    fun rank(
        mixes: List<Pair<Seed, List<Song>>>,
        affinity: Map<String, Double>,
        exclude: Set<String>,
        shown: Set<String> = emptySet(),
        coldArtists: Set<String> = emptySet(),
    ): List<Song> {
        val maxAffinity = affinity.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        class Entry(val song: Song, var score: Double = 0.0, var hits: Int = 0, val from: Int)
        val entries = LinkedHashMap<String, Entry>()
        mixes.forEachIndexed { which, (seed, mix) ->
            mix.distinctBy { titleKey(it.title) }.forEachIndexed { position, song ->
                val key = titleKey(song.title)
                if (key.isBlank() || key in exclude) return@forEachIndexed
                val entry = entries.getOrPut(key) { Entry(song, from = which) }
                entry.score += seed.weight / (1.0 + position / 8.0)
                entry.hits++
            }
        }
        val ordered = entries.map { (key, e) ->
            val artist = artistKey(e.song.artist)
            val familiar = kotlin.math.sqrt(((affinity[artist] ?: 0.0) / maxAffinity).coerceIn(0.0, 1.0))
            var score = e.score + 0.35 * (e.hits - 1) + 0.4 * familiar
            if (key in shown) score -= 0.25
            if (artist in coldArtists) score -= 0.8
            if (isLabel(artist)) score -= 0.1
            e to score
        }.sortedByDescending { it.second }.map { it.first }
        return blend(ordered.map { it.song to it.from }.let { all -> val once = distinctSongs(all.map { it.first }).mapTo(HashSet()) { it.playId }; all.filter { it.first.playId in once } })
    }

    /** One of each song, even when uploads name it differently: "Kalyani", "Kalyani ARJN" by ARJN, "Kalyani song". */
    fun distinctSongs(songs: List<Song>): List<Song> {
        class Kept(val key: String, val artist: String)
        val kept = mutableListOf<Kept>()
        return songs.filter { s ->
            val key = titleKey(s.title)
            val artist = s.artist.lowercase().replace(Regex("""[^\p{L}\p{N}]"""), "")
            fun extra(long: String, short: String): String? = if (short.length >= 3 && long.startsWith(short)) long.removePrefix(short) else null
            val seen = kept.any { k ->
                if (k.key == key) return@any true
                val rest = extra(key, k.key) ?: extra(k.key, key) ?: return@any false
                rest == "song" || rest.length >= 3 && (rest in artist || rest in k.artist || (artist.length >= 4 && artist in rest) || (k.artist.length >= 4 && k.artist in rest))
            }
            if (!seen) kept += Kept(key, artist)
            !seen
        }
    }

    /**
     * Best first, but varied: the same artist not again within four songs, and the same source not
     * three times running, as long as there's something nearly as good to put there instead.
     */
    private fun blend(ranked: List<Pair<Song, Int>>): List<Song> {
        val left = ranked.toMutableList()
        val out = mutableListOf<Pair<Song, Int>>()
        while (left.isNotEmpty()) {
            val recentArtists = out.takeLast(4).map { artistKey(it.first.artist) }
            val lastSources = out.takeLast(2).map { it.second }
            val window = left.subList(0, minOf(12, left.size))
            val at = window.indexOfFirst { (song, from) -> artistKey(song.artist) !in recentArtists && !(lastSources.size == 2 && lastSources.all { it == from }) }
                .takeIf { it >= 0 } ?: window.indexOfFirst { artistKey(it.first.artist) !in recentArtists }.coerceAtLeast(0)
            out += left.removeAt(at)
        }
        return out.map { it.first }
    }

    /** The same songs, with one artist's kept apart where possible. */
    fun spread(songs: List<Song>): List<Song> = blend(songs.map { it to artistKey(it.artist).hashCode() })

    /** Artists you skip more than you play. */
    fun coldArtists(stats: Collection<PlayStat>): Set<String> = stats.groupBy { artistKey(it.song.artist) }
        .filter { (key, list) -> key.isNotBlank() && !isLabel(key) && list.sumOf { it.skips } >= 3 && list.sumOf { it.skips } > list.sumOf { it.plays } / 2 }.keys

    fun isLabel(artistKey: String) = artistKey in LABEL_CHANNELS

    fun titleKey(title: String) = YouTubeExtractorService.normalizeTitleForDedup(com.daydreamin.app.data.repository.cleanVideoTitle(title))

    /** "Arijit Singh - Topic", "ArijitSinghVEVO", "Arijit Singh Official", "Arijit Singh, Shreya Ghoshal" -> "arijitsingh". */
    fun artistKey(artist: String): String = primaryArtist(artist).lowercase().replace(Regex("""[^\p{L}\p{N}]"""), "").removeSuffix("vevo")

    /**
     * The main artist, readable: "Arijit Singh - Topic" -> "Arijit Singh"; "KR\$NA x Seedhe Maut" -> "KR\$NA";
     * "Krishna Das Music" -> "Krishna Das" — YouTube radio mixes name the uploading channel, and a
     * channel called "<artist> Music" / "<artist> Official" is that artist.
     */
    fun primaryArtist(artist: String): String = artist
        .replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""VEVO$"""), "")
        .replace(Regex("""\s+(Official(\s+Channel)?|Music|Records|Official Music)$""", RegexOption.IGNORE_CASE), "")
        .split(Regex("""\s*(,|&|/|\bx\b|\bfeat\.?|\bft\.?)\s*""", RegexOption.IGNORE_CASE))
        .firstOrNull { it.isNotBlank() } // "X Ambassadors" splits to ["", "Ambassadors"]
        ?.trim()
        ?: artist.trim()
}

/** No more than [max] songs by any one artist, keeping the order otherwise. */
internal fun List<Song>.capPerArtist(max: Int): List<Song> {
    val counts = HashMap<String, Int>()
    return filter { s ->
        val key = Recommender.artistKey(s.artist)
        val n = counts[key] ?: 0
        if (n >= max) false else { counts[key] = n + 1; true }
    }
}
