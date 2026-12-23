package com.daydreamin.app.data.repository

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.youtube.YtTrack
import java.text.Normalizer
import kotlin.math.log10
import kotlin.math.pow

/**
 * Turns what three catalogs answered into one list with the song you meant first.
 *
 *  - YouTube Music's songs: the official catalog, ordered by Google's own idea of relevance.
 *  - iTunes: another catalog, with the best artwork and album names.
 *  - YouTube's videos: everything else (indie uploads, mashups, songs no label has), and the only
 *    source that says how many people actually listen to something.
 *
 * Entries for the same recording are gathered into one. Each is scored by how well its words match
 * yours, times how known it is: a billion views beats an unknown song that happens to share the title.
 */
object SearchRanking {

    // ---- words

    /** Lower case, accents off, punctuation out; "KR$NA" reads as "krsna". Letters of every script stay. */
    fun fold(s: String): String = Normalizer.normalize(s.lowercase().replace('$', 's'), Normalizer.Form.NFD)
        .replace(LATIN_ACCENTS, "").replace("'", "").replace("’", "")
        .replace(NOT_WORD, " ").trim()

    private val LATIN_ACCENTS = Regex("[\\u0300-\\u036f]")
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}\\p{M}]+")

    /** One spelling for the many ways the same sound gets typed: raataan/ratan, kesariya/kesarya, channa/chana. */
    private fun sound(word: String): String = word
        .replace("aa", "a").replace("ee", "i").replace("oo", "u").replace("iy", "y").replace("ph", "f")
        .replace('w', 'v').replace('z', 'j').replace('q', 'k')
        .replace(DOUBLED, "$1")

    private val DOUBLED = Regex("(.)\\1+")

    private class Word(val text: String) { val sound = sound(text) }
    private fun words(folded: String) = folded.split(' ').filter { it.isNotEmpty() }.map(::Word)

    /** How well a typed word fits a word in a title: 1 the same, 0 not at all. [typing]: it may be unfinished. */
    private fun fit(typed: Word, word: Word, typing: Boolean): Double = when {
        typed.text == word.text -> 1.0
        typed.sound == word.sound && typed.text.length > 2 -> 0.95
        typing && word.text.startsWith(typed.text) -> 0.9
        typed.text.length >= 4 && word.text.length >= 4 && (word.text.contains(typed.text) || typed.text.contains(word.text)) -> 0.8
        minOf(typed.text.length, word.text.length) >= 4 -> maxOf(similarity(typed.text, word.text), similarity(typed.sound, word.sound)).let { if (it >= 0.7) it * 0.95 else 0.0 }
        else -> 0.0
    }

    /** Edit-distance similarity, 0 to 1, counting two swapped letters as one slip. */
    fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val same = if (a[i - 1] == b[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + same)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        return 1.0 - d[a.length][b.length].toDouble() / maxOf(a.length, b.length)
    }

    /** Words people add around a title that say nothing about which song it is. */
    private val FILLER = setOf("song", "songs", "full", "official", "video", "audio", "lyrics", "lyric", "lyrical", "music", "mp3", "hd", "4k", "by", "ft", "feat", "from", "movie", "film", "gana", "gaana", "download", "play")

    /** Another take on a song, and how much less likely it's what you meant unless you say so. */
    private val VERSIONS = linkedMapOf(
        "karaoke" to 0.25, "ringtone" to 0.2, "reaction" to 0.15, "tutorial" to 0.2, "teaser" to 0.2, "trailer" to 0.2, "jukebox" to 0.35, "status" to 0.3,
        "tribute" to 0.3, "amv" to 0.2, "female" to 0.5, "cover" to 0.45, "instrumental" to 0.4, "nightcore" to 0.4, "parody" to 0.3, "slowed" to 0.55, "reverb" to 0.6, "sped" to 0.5, "8d" to 0.5,
        "lofi" to 0.6, "mashup" to 0.6, "jhankar" to 0.5, "remix" to 0.6, "flip" to 0.6, "bootleg" to 0.5, "dj" to 0.65, "live" to 0.65, "concert" to 0.5, "acoustic" to 0.7, "unplugged" to 0.7,
        "reprise" to 0.75, "extended" to 0.8, "demo" to 0.6,
    )
    private fun withLofi(folded: String) = folded.replace("lo fi", "lofi")
    private fun versionsIn(folded: String): Set<String> = withLofi(folded).split(' ').filterTo(HashSet()) { it in VERSIONS }

    private val BRACKETS = Regex("""[(\[][^()\[\]]*[)\]]""")
    private val FEATURING = Regex("""\s+(feat|ft)\.?\s.*$""", RegexOption.IGNORE_CASE)

    /** The title itself: no "(From …)", no "feat. …". */
    private fun core(title: String): String = fold(title.replace(BRACKETS, " ").replace(FEATURING, "")).ifEmpty { fold(title) }

    // ---- the same song, from another upload

    /** "Sohnea 2" isn't "Sohnea": the title followed by a number or a part that wasn't asked for. */
    private fun isSequel(wantedCore: String, found: String): Boolean =
        Regex("(^| )" + Regex.escape(wantedCore) + " (\\d{1,2}|ii|iii|iv|part|pt|chapter|returns|reloaded)( |$)").containsMatchIn(found) ||
            wantedCore.split(' ').last().let { it.length <= 2 && it.toIntOrNull() != null && " $it " !in " $found " }

    /**
     * How well an upload can stand in for a song whose own one won't play: 0 if it isn't that song,
     * higher is closer. The title has to be all there, by the same artist, the same version, and about
     * the same length: a different song by the right artist is worse than none.
     */
    fun standsInFor(title: String, artist: String, seconds: Int, upload: YtTrack): Double {
        val wanted = core(title)
        val around = withLofi(fold(upload.title))
        val aroundWords = words(around)
        val versions = versionsIn(fold(title))
        if (versionsIn(around) != versions || (NOT_THE_SONG.containsMatchIn(around) && !NOT_THE_SONG.containsMatchIn(fold(title)))) return 0.0
        val wantedWords = words(wanted)
        if (nonLatin(title) != nonLatin(upload.title)) {
            // The same title in another script can't be compared: the artist and a matching length have to do.
            val credited = words(fold(artist)).any { p -> p.text.length >= 3 && p.text !in COMMON_NAMES && aroundWords.any { it.text == p.text } || fold(upload.artist).replace(" ", "").contains(p.text) && p.text.length >= 4 && p.text !in COMMON_NAMES }
            return if (credited && seconds > 0 && kotlin.math.abs(upload.durationSeconds - seconds) <= 3) 1.0 else 0.0
        }
        if (wantedWords.isEmpty() || !wantedWords.all { w -> aroundWords.any { fit(w, it, false) >= 0.93 } }) return 0.0
        if (isSequel(wanted, around)) return 0.0
        // What the upload itself is called, once artist names and clutter are off, mustn't be a longer, different title.
        val credits = words(fold(artist) + " " + fold(upload.artist)).map { it.text }.toSet()
        val own = words(core(upload.toSong().title)).filter { it.text !in FILLER && it.text !in credits }
        val stray = own.count { o -> wantedWords.none { fit(it, o, false) >= 0.8 } }
        val people = words(fold(artist)).filter { it.text.length >= 3 && it.text !in COMMON_NAMES }
        val channel = fold(upload.artist).replace(" ", "")
        val byThem = people.isEmpty() || people.any { p -> aroundWords.any { it.text == p.text } || p.text in channel }
        val gap = if (seconds > 0 && upload.durationSeconds > 0) kotlin.math.abs(upload.durationSeconds - seconds) else null
        if (upload.durationSeconds in 1..44 && (seconds == 0 || seconds >= 60)) return 0.0
        if (gap != null && gap > maxOf(25, seconds / 8)) return 0.0
        // Not their name on it: only if everything else says it's the same recording.
        if (!byThem && !(gap != null && gap <= 3 && stray == 0)) return 0.0
        if (stray > 3 && (gap == null || gap > 6)) return 0.0
        return 2.0 - 0.15 * stray - (gap?.let { it / 25.0 } ?: 0.4) + 0.5 * fame(upload.viewCount) + (if (byThem) 0.5 else 0.0)
    }
    private val NOT_THE_SONG = Regex("\\b(behind the scenes|making of|bts|explained|review|interview|breakdown|whatsapp|full album|dance|choreography|tutorial|drum|guitar|piano)\\b")

    /** Whether [foundTitle] by [foundArtist] names the same song (any recording of it). */
    fun sameSong(title: String, artist: String, foundTitle: String, foundArtist: String): Boolean {
        if (nonLatin(title) != nonLatin(foundTitle)) return words(fold(artist)).any { p -> p.text.length >= 3 && p.text !in COMMON_NAMES && p.text in fold(foundArtist) }
        val a = words(core(title)); val b = words(core(foundTitle) + " " + fold(foundTitle))
        if (a.isEmpty() || !a.all { w -> b.any { fit(w, it, false) >= 0.8 } }) return false
        if (isSequel(core(title), fold(foundTitle))) return false
        val people = words(fold(artist)).filter { it.text.length >= 3 && it.text !in COMMON_NAMES }
        val credited = fold("$foundArtist $foundTitle")
        return people.isEmpty() || people.any { it.text in credited || it.text in credited.replace(" ", "") }
    }

    // ---- entries

    private class Entry(val song: Song, val ytRank: Int?, val itunesRank: Int?, val album: String = "") {
        val core = core(song.title)
        val coreWords = words(core)
        val titleWords = words(withLofi(fold(song.title)))
        val artistFold = fold(song.artist)
        val artistWords = words(artistFold).let { w -> w + w.zipWithNext { a, b -> Word(a.text + b.text) } }
        val albumWords = words(fold(album))
        val versions = versionsIn(fold(song.title))
    }

    private class Group(first: Entry) {
        val entries = mutableListOf(first)
        val lead get() = entries.first()
        var views = 0L
        var videoRank: Int? = null

        /** The same recording: same title and version, and an artist in common. */
        fun takes(e: Entry): Boolean {
            val l = lead
            if (l.versions != e.versions) return false
            if (l.coreWords.filter { it.text.toIntOrNull() != null }.map { it.text } != e.coreWords.filter { it.text.toIntOrNull() != null }.map { it.text }) return false
            if (l.core != e.core && similarity(l.core.replace(" ", ""), e.core.replace(" ", "")) < 0.88) return false
            return l.artistWords.any { a -> a.text.length >= 3 && a.text !in COMMON_NAMES && e.artistWords.any { it.text == a.text || it.sound == a.sound } } || l.artistFold == e.artistFold
        }
    }
    private val COMMON_NAMES = setOf("the", "and", "singh", "dj", "music", "records", "khan", "kumar", "various", "artists", "band", "feat", "official")

    private fun nonLatin(s: String) = s.count { it.isLetter() && it.code > 0x24F } > s.count { it.isLetter() } / 2

    /** Long enough to be a line from the song rather than its name. */
    fun looksLikeLyrics(query: String): Boolean = words(fold(query)).size >= 6

    /**
     * [corrected]: the spelling YouTube suggested, if it did. [lyricHits]: for a line of lyrics, songs
     * looked up from the videos that line turned up.
     */
    fun rank(query: String, music: List<YtTrack>, itunes: List<Song>, videos: List<YtTrack>, corrected: String? = null, lyricHits: List<YtTrack> = emptyList()): List<Song> {
        val lyrics = looksLikeLyrics(query)
        val typed = Ask(query)
        val groups = mutableListOf<Group>()
        fun add(e: Entry) { groups.firstOrNull { it.takes(e) }?.entries?.add(e) ?: groups.add(Group(e)) }
        lyricHits.forEachIndexed { i, t -> add(Entry(t.toSong(), i, null)) }
        music.forEachIndexed { i, t -> add(Entry(t.toSong(), i, null)) }
        itunes.forEachIndexed { i, s -> add(Entry(s, null, i, s.album)) }

        // Videos: how known each song is, and the songs only YouTube has.
        val loose = mutableListOf<Pair<Int, YtTrack>>()
        videos.forEachIndexed { rank, v ->
            val title = " " + withLofi(fold(v.title)) + " "
            val around = title + fold(v.artist).let { " $it ${it.replace(" ", "")} " }
            val versions = versionsIn(title.trim())
            val owners = groups.filter { g ->
                val l = g.lead
                l.versions == versions && l.core.isNotEmpty() && " ${l.core} " in title && (
                    l.artistWords.any { a -> a.text.length >= 3 && a.text !in COMMON_NAMES && l.coreWords.none { it.text == a.text } && " ${a.text} " in around } ||
                        g.entries.any { e -> e.albumWords.any { w -> w.text.length >= 4 && w.text !in FILLER && l.coreWords.none { it.text == w.text } && " ${w.text} " in title } && v.toSong().artist == cleanChannelName(v.artist) }
                    )
            }
            // Of several that fit ("Hello" and "Hello Hello"), the fullest title is the one.
            val owner = owners.maxByOrNull { it.lead.core.length }
            if (owner != null) {
                owner.views = maxOf(owner.views, v.viewCount)
                if (owner.videoRank == null) owner.videoRank = rank
            } else loose += rank to v
        }

        // YouTube's idea of the right spelling is a guess ("nanchaku" isn't "nunchaku"): it only counts when
        // nothing well known is called what was actually typed.
        val typedCore = core(query)
        val meantIt = groups.any { g -> g.views >= 300_000 && g.entries.any { it.core == typedCore } } || loose.any { (_, v) -> v.viewCount >= 1_000_000 && core(v.toSong().title) == typedCore }
        val respelled = corrected?.takeIf { fold(it) != fold(query) && !meantIt }?.let { Ask(it) }
        fun fits(e: Entry, wantsArtist: Boolean) = maxOf(typed.relevance(e, wantsArtist), 0.94 * (respelled?.relevance(e, wantsArtist) ?: 0.0))

        // "arijit singh": most of the official results are by who you typed, so you want their songs.
        val asked = respelled ?: typed
        val byThem = music.take(10).count { t -> Entry(t.toSong(), 0, null).let { typed.isArtist(it, 0.93) || asked.isArtist(it, 0.93) } }
        // …unless the name is better known as a song: "Inaam" is Anuv Jain's, not a request for a singer called Inaam.
        val asSong = maxOf(
            groups.filter { g -> g.entries.any { it.core == typedCore } && !typed.isArtist(g.lead, 0.93) }.maxOfOrNull { it.views } ?: 0,
            loose.filter { (_, v) -> v.durationSeconds in 60..600 && versionsIn(fold(v.title)).isEmpty() && (core(v.toSong().title) + " ").startsWith("$typedCore ") && !typed.isArtist(Entry(v.toSong(), null, null), 0.93) }.maxOfOrNull { it.second.viewCount } ?: 0,
        )
        val asArtist = groups.filter { typed.isArtist(it.lead, 0.93) }.maxOfOrNull { it.views } ?: 0
        val wantsArtist = music.isNotEmpty() && byThem >= minOf(10, music.size) * 0.4 && !(asSong >= 300_000 && asSong > asArtist)

        class Ranked(val song: Song, val relevance: Double, val score: Double)
        val known = groups.map { g ->
            val relevance = g.entries.take(6).maxOf { fits(it, wantsArtist) }
                .let { r -> if (lyrics && (g.videoRank != null || g.entries.any { it.ytRank != null && it.ytRank < 3 })) maxOf(r, 0.6) else r }
            val yt = g.entries.mapNotNull { it.ytRank }.minOrNull()
            val it2 = g.entries.mapNotNull { it.itunesRank }.minOrNull()
            val fame = near(yt) + 0.35 * near(it2) + 1.5 * fame(g.views) + (if (lyrics) 1.5 else 0.3) * near(g.videoRank) + 0.05 * (g.entries.size - 1).coerceAtMost(4)
            Ranked(merged(g), relevance, relevance.pow(1.6) * (0.6 + fame))
        }
        val uploads = loose.mapNotNull { (rank, v) ->
            if (v.durationSeconds !in 50..1_200) return@mapNotNull null
            val e = Entry(v.toSong(), null, null)
            val relevance = fits(Entry(v.toSong().copy(title = v.title), null, null), false).let { if (lyrics) maxOf(it, 0.5) else it }
            if (relevance < 0.6 && !lyrics) return@mapNotNull null
            Ranked(e.song, relevance, 0.7 * relevance.pow(1.6) * (0.6 + 1.5 * fame(v.viewCount) + 0.5 * near(rank)))
        }
        val all = (known + uploads).sortedByDescending { it.score }
        val best = all.firstOrNull()?.score ?: return emptyList()
        // The tail: nothing that barely matches, unless there's little else.
        val good = all.filter { it.relevance >= 0.4 && it.score >= best * 0.08 }
        return (if (good.size >= 5) good else all.take(10)).map { it.song }.distinctBy { it.playId }.take(50)
    }

    private fun near(rank: Int?): Double = if (rank == null) 0.0 else 1.0 / (1.0 + rank / 4.0)
    /** 0 at ten thousand views, 1 at a few billion. */
    private fun fame(views: Long): Double = if (views <= 10_000) 0.0 else ((log10(views.toDouble()) - 4) / 5.4).coerceIn(0.0, 1.0)

    /** Plays from YouTube Music's own upload (so no second lookup, and the right recording), with iTunes' artwork and album. */
    private fun merged(g: Group): Song {
        val yt = g.entries.filter { it.ytRank != null }.minByOrNull { it.ytRank!! }?.song
        val it2 = g.entries.filter { it.itunesRank != null }.minByOrNull { it.itunesRank!! }?.song
        if (yt == null) return it2 ?: g.lead.song
        if (it2 == null) return yt
        // Everyone credited, not only the first name YouTube gives.
        val credits = if (fold(yt.artist) in fold(it2.artist)) it2.artist else yt.artist
        return yt.copy(artist = credits, cover = it2.cover.ifBlank { yt.cover }, coverXl = it2.coverXl.ifBlank { yt.coverXl }, album = it2.album, artistId = it2.artistId, genre = it2.genre, duration = yt.duration.takeIf { it > 0 } ?: it2.duration)
    }

    private class Ask(query: String) {
        private val folded = withLofi(fold(query))
        private val versions = versionsIn(folded)
        private val foreign = nonLatin(query)
        private val all = words(folded)
        private val typed = all.filter { it.text !in FILLER }.ifEmpty { all }

        fun isArtist(e: Entry, atLeast: Double = 0.88): Boolean = typed.isNotEmpty() && typed.withIndex().all { (i, w) -> e.artistWords.any { fit(w, it, i == typed.lastIndex) >= atLeast } }

        fun relevance(e: Entry, wantsArtist: Boolean): Double {
            if (typed.isEmpty()) return 0.0
            // Typed in one script, titled in another: the words can't be compared, so trust the catalog's order.
            if (foreign != nonLatin(e.song.title)) return 0.72 * versionFactor(e)
            var weight = 0.0
            var matched = 0.0
            val used = HashSet<Word>()
            typed.forEachIndexed { i, w ->
                val typing = i == typed.lastIndex
                val inTitle = e.titleWords.maxByOrNull { fit(w, it, typing) }
                val t = inTitle?.let { fit(w, it, typing) } ?: 0.0
                val a = e.artistWords.maxOfOrNull { fit(w, it, typing) } ?: 0.0
                val b = e.albumWords.maxOfOrNull { fit(w, it, false) } ?: 0.0
                if (t >= 0.7 && t >= a && inTitle != null) used += inTitle
                val importance = 1.0 + w.text.length.coerceAtMost(8) / 4.0
                weight += importance
                matched += importance * maxOf(t, a * 0.98, b * 0.85)
            }
            val coverage = matched / weight
            // Of the title's own words, how many you typed: "Perfect" fits "perfect" better than "Perfect Strangers".
            val precision = if (e.coreWords.isEmpty()) 0.0 else e.coreWords.count { c -> used.any { it.text == c.text } || typed.any { fit(it, c, false) >= 0.7 } }.toDouble() / e.coreWords.size
            val whole = when {
                isArtist(e) -> if (wantsArtist) 1.0 else 0.8
                wantsArtist && used.isNotEmpty() && e.artistWords.none { a -> typed.any { fit(it, a, false) >= 0.8 } } -> 0.45
                else -> 0.72 + 0.28 * precision
            }
            return (coverage * whole * versionFactor(e)).coerceIn(0.0, 1.0)
        }

        private fun versionFactor(e: Entry): Double {
            val extra = e.versions.filter { it !in versions }.minOfOrNull { VERSIONS.getValue(it) } ?: 1.0
            val missing = if (versions.isNotEmpty() && e.versions.none { it in versions }) 0.35 else 1.0
            return extra * missing
        }
    }
}
