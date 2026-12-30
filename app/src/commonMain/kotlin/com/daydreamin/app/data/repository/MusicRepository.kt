package com.daydreamin.app.data.repository

import com.daydreamin.app.data.model.LyricsResponse
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.remote.AppleChartSong
import com.daydreamin.app.data.remote.ItunesRssEntry
import com.daydreamin.app.data.remote.ItunesSearchItem
import com.daydreamin.app.data.remote.LrcLibEntry
import com.daydreamin.app.data.remote.NetworkModule
import com.daydreamin.app.data.youtube.ResolvedStream
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.data.youtube.YtPlaylist
import com.daydreamin.app.data.youtube.YtTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import com.daydreamin.app.data.Region
import com.daydreamin.app.platform.Log
import kotlinx.coroutines.withContext

/**
 * Everything here talks to either a free public API (iTunes, LRCLIB) or resolves audio
 * on-device via [YouTubeExtractorService] — there is no backend of ours anywhere in this
 * chain, so the app works fully offline-of-a-server, anywhere, for free.
 */
class MusicRepository {

    private val itunes get() = NetworkModule.itunes
    private val lrcLib get() = NetworkModule.lrcLib

    /** iTunes alone: its artwork for a song already known by name (imported playlists). */
    suspend fun catalogSearch(query: String): Result<List<Song>> = safeCall {
        itunes.search(term = query, country = Region.country).results.filter { it.trackName.isNotBlank() }.map { it.toSong() }
    }

    private val searches = object : LinkedHashMap<String, Pair<Long, List<Song>>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<Song>>>?) = size > 40
    }
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The search behind every search box: YouTube Music, iTunes and YouTube's videos all at once,
     * ranked into one list by [SearchRanking]. A slow or broken source never holds up the others:
     * once YouTube Music has answered, the rest get a moment more and then it goes on without them.
     */
    suspend fun smartSearch(query: String): Result<List<Song>> = safeCall {
        val asked = query.trim()
        val key = SearchRanking.fold(asked).ifEmpty { asked }
        synchronized(searches) { searches[key] }?.let { (at, songs) -> if (System.currentTimeMillis() - at < SEARCH_KEEP_MS) return@safeCall songs }

        val started = System.currentTimeMillis()
        val music = background.async { runCatching { YouTubeExtractorService.searchSongs(asked) } }
        val videos = background.async { runCatching { YouTubeExtractorService.searchVideos(asked) } }
        val catalog = background.async { runCatching { itunes.search(term = asked, country = Region.country).results.filter { it.trackName.isNotBlank() }.map { it.toSong() } } }
        try {
            fun left(untilMs: Long) = (untilMs - (System.currentTimeMillis() - started)).coerceAtLeast(1)
            // The usual case: YouTube Music answers in half a second. When it's struggling, the other two
            // carry the search on their own rather than you waiting for it.
            var songs = withTimeoutOrNull(left(PATIENCE_MS)) { music.await() }
            val answered = songs?.isSuccess == true
            var seen = withTimeoutOrNull(left(if (answered) PATIENCE_MS else SLOW_MS)) { videos.await() }
            var stored = withTimeoutOrNull(left(if (answered) PATIENCE_MS else SLOW_MS)) { catalog.await() }
            if (songs?.isSuccess != true && seen?.getOrNull()?.tracks.isNullOrEmpty()) {
                // Neither side of YouTube came through (a dropped connection, say): once more, unhurried.
                songs = withTimeoutOrNull(left(GIVE_UP_MS)) { music.await() }
                seen = withTimeoutOrNull(8_000) { runCatching { YouTubeExtractorService.searchVideos(asked) } } ?: seen
                stored = stored ?: withTimeoutOrNull(500) { catalog.await() }
            }

            val spelled = seen?.getOrNull()?.correction ?: songs?.getOrNull()?.correction
            var official = songs?.getOrNull()?.tracks.orEmpty()
            // Spelled wrongly: the official catalog is asked again with the right spelling.
            if (answered && spelled != null && SearchRanking.fold(spelled) != key) {
                official = (official + withTimeoutOrNull(3_000) { runCatching { YouTubeExtractorService.searchSongs(spelled).tracks }.getOrNull() }.orEmpty()).distinctBy { it.videoId }
            }
            val clips = seen?.getOrNull()?.tracks.orEmpty()
            // A line of lyrics: the videos it turns up name the song; look those up in the catalog.
            val lyricHits = if (!answered || !SearchRanking.looksLikeLyrics(asked)) emptyList() else withTimeoutOrNull(4_000) {
                clips.take(2).map { v -> background.async { runCatching { YouTubeExtractorService.searchSongs(cleanVideoTitle(v.title).take(60)).tracks.take(1) }.getOrDefault(emptyList()) } }.awaitAll().flatten()
            }.orEmpty()

            val gathered = System.currentTimeMillis() - started
            val ranked = SearchRanking.rank(asked, official, stored?.getOrNull().orEmpty(), clips, spelled, lyricHits)
            Log.d("Search", "'$asked': ${ranked.size} songs in ${System.currentTimeMillis() - started}ms (sources ${gathered}ms: ${official.size} official${if (answered) "" else ", not answering"}, ${clips.size} videos, ${stored?.getOrNull()?.size ?: "no"} iTunes)")
            // Nothing at all because nothing could be reached is an error, not "no such song".
            if (ranked.isEmpty()) throw songs?.exceptionOrNull() ?: seen?.exceptionOrNull() ?: if (songs == null && seen == null) java.io.IOException("search timed out") else return@safeCall emptyList()
            if (answered && seen?.isSuccess == true && ranked.isNotEmpty()) synchronized(searches) { searches[key] = System.currentTimeMillis() to ranked }
            ranked
        } finally {
            catalog.cancel()
        }
    }

    suspend fun searchPlaylists(query: String): Result<List<YtPlaylist>> = safeCall {
        YouTubeExtractorService.searchPlaylists(query)
    }

    suspend fun playlistTracks(playlistUrl: String): Result<List<Song>> = safeCall {
        YouTubeExtractorService.fetchPlaylistTracks(playlistUrl).map { it.toSong() }
    }

    /**
     * What's being streamed most in [country] (Apple Music), falling back to the iTunes Store
     * chart if that feed is down. The store chart ranks paid downloads, so it's the weaker
     * signal — ringtones and novelty buys are filtered out of it.
     */
    suspend fun popular(country: String): Result<List<Song>> = safeCall {
        val streamed = runCatching {
            NetworkModule.appleCharts.mostPlayed(country.lowercase()).feed.results.map { it.toSong() }
        }.getOrDefault(emptyList())
        streamed.ifEmpty {
            itunes.chart(country.lowercase()).feed.entry.map { it.toSong() }
                .filterNot { s -> NOVELTY.containsMatchIn(s.title) }
        }
    }

    private fun AppleChartSong.toSong() = Song(
        id = id,
        title = name,
        artist = artistName,
        cover = artworkUrl100.replace("100x100bb", "200x200bb"),
        coverXl = artworkUrl100.replace("100x100bb", "600x600bb"),
        genre = genres.firstOrNull()?.name ?: "Music",
    )

    /**
     * Resolves a playable stream URL for [song] and, as a bonus, YouTube's related tracks for
     * free in the same call. Most songs already carry a known [Song.videoId] (search results,
     * radio mix, recommendations), so that exact video is tried first — but a specific video id
     * can turn out unplayable (no separate audio stream, taken down, region-locked) with no
     * warning until extraction actually runs. When that happens, fall back to a fresh
     * artist+title search instead of failing outright — [YouTubeExtractorService.resolveForSong]
     * already tries several candidate videos, so a different upload of the same song usually
     * plays fine even when the one id we had didn't.
     */
    suspend fun resolveStream(song: Song): Result<ResolvedStream> = safeCall {
        val videoId = song.videoId?.takeIf { it.isNotBlank() }
        if (videoId != null) {
            val direct = runCatching { YouTubeExtractorService.resolveVideoId(videoId) }
            if (direct.isSuccess) return@safeCall direct.getOrThrow()
        }
        YouTubeExtractorService.resolveForSong(song.artist, song.title, song.duration, not = videoId)
    }

    /**
     * Lyrics for this recording: [seconds] is how long it is. The same song's album, film and video
     * versions are timed differently, so timed lyrics are only used when they were made for one of
     * the same length; otherwise the words are shown without following along.
     */
    suspend fun lyrics(artist: String, title: String, seconds: Int = 0): Result<LyricsResponse> = safeCall {
        val cleanArtist = normalizeForLyrics(artist)
        val cleanTitle = normalizeForLyrics(title)
        // YouTube-sourced songs (Up Next, search-via-YouTube) often carry a noisy "artist" —
        // an uploader/channel name rather than a real artist — so fielded search alone misses
        // often; a primary-artist split and a loose combined-text search catch most of those.
        val primaryArtist = cleanArtist
            .split(Regex("""[,&]|\bfeat\.?\b|\bft\.?\b""", RegexOption.IGNORE_CASE))
            .firstOrNull()?.trim().orEmpty()

        val attempts: List<suspend () -> List<LrcLibEntry>> = listOfNotNull(
            { lrcLib.search(cleanArtist, cleanTitle) },
            if (primaryArtist.isNotBlank() && primaryArtist != cleanArtist) {
                { lrcLib.search(primaryArtist, cleanTitle) }
            } else null,
            { lrcLib.searchByQuery("$cleanArtist $cleanTitle") },
        )

        // If *every* request failed outright (rather than answering "nothing found"), say so —
        // the caller shows "you're offline" instead of the misleading "this song has no lyrics".
        var failures = 0
        var lastFailure: Throwable? = null
        val found = mutableListOf<LrcLibEntry>()
        fun gap(e: LrcLibEntry) = if (seconds > 0 && e.duration > 0) kotlin.math.abs(e.duration - seconds) else 0.0
        fun timed() = found.filter { !it.syncedLyrics.isNullOrBlank() && gap(it) <= LYRICS_DRIFT_S }.minByOrNull { gap(it) }
        for (attempt in attempts) {
            val results = runCatching { attempt() }.getOrElse { failures++; lastFailure = it; emptyList() }
            found += results.filter { it.trackName.isBlank() || SearchRanking.sameSong(title, artist, it.trackName, it.artistName) }
            timed()?.let { return@safeCall LyricsResponse(it.syncedLyrics, it.plainLyrics) }
        }
        // None timed to this recording: the nearest one's words.
        found.sortedBy { gap(it) }.firstNotNullOfOrNull { e ->
            e.plainLyrics?.takeIf { it.isNotBlank() } ?: e.syncedLyrics?.replace(Regex("""\[[0-9:.]+]\s*"""), "")?.takeIf { it.isNotBlank() }
        }?.let { return@safeCall LyricsResponse(null, it) }

        val directResult = runCatching { lrcLib.get(cleanArtist, cleanTitle) }
        if (directResult.isFailure && directResult.exceptionOrNull() is java.io.IOException && failures == attempts.size) {
            throw directResult.exceptionOrNull() ?: lastFailure!!
        }
        val direct = directResult.getOrNull()?.let { if (gap(it) <= LYRICS_DRIFT_S) it else it.copy(syncedLyrics = null) }
        if (direct != null && (!direct.syncedLyrics.isNullOrBlank() || !direct.plainLyrics.isNullOrBlank())) {
            return@safeCall LyricsResponse(direct.syncedLyrics, direct.plainLyrics)
        }

        LyricsResponse(null, null)
    }

    private companion object {
        /** Timed lyrics this many seconds longer or shorter than the song are for another recording. */
        const val LYRICS_DRIFT_S = 4.0
        const val SEARCH_KEEP_MS = 15 * 60_000L
        /** How long each catalog gets before the search goes on without it. */
        const val PATIENCE_MS = 1_800L
        const val SLOW_MS = 4_000L
        const val GIVE_UP_MS = 12_000L
    }

    internal fun ItunesSearchItem.asSong(): Song = toSong()

    private fun ItunesSearchItem.toSong(): Song {
        val cover = artworkUrl100.replace("100x100bb", "200x200bb")
        val coverXl = artworkUrl100.replace("100x100bb", "600x600bb")
        val id = if (trackId != 0L) trackId else collectionId
        return Song(
            id = id.toString(),
            title = trackName,
            artist = artistName,
            artistId = artistId,
            album = collectionName,
            cover = cover,
            coverXl = coverXl,
            duration = (trackTimeMillis / 1000).toInt(),
            genre = primaryGenreName,
        )
    }

    private fun ItunesRssEntry.toSong(): Song {
        val artUrl = images.lastOrNull()?.label.orEmpty()
        val cover = artUrl.replace("170x170bb", "200x200bb")
        val coverXl = artUrl.replace("170x170bb", "600x600bb")
        return Song(
            id = id.attributes.imId,
            title = name.label,
            artist = artist.label,
            album = collection.name.label.ifBlank { "Single" },
            cover = cover,
            coverXl = coverXl,
            genre = category.attributes.label,
        )
    }

    private fun normalizeForLyrics(text: String): String {
        if (text.isBlank()) return text
        var t = Regex("""\(.*?\)""").replace(text, "")
        t = Regex("""\[.*?]""").replace(t, "")
        t = Regex("""\b(feat|ft)\.?\s.*""", RegexOption.IGNORE_CASE).replace(t, "")
        return t.trim()
    }

    private suspend fun <T> safeCall(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
        runCatching { block() }
    }
}

fun YtTrack.toSong(): Song {
    val channel = cleanChannelName(artist)
    val clean = cleanVideoTitle(title)
    // "Queen – Bohemian Rhapsody" by "Queen Official": the name before the dash is the artist.
    val named = Regex("""^(.{2,60}?)\s+[-–—]\s+(.+)$""").find(clean)?.takeIf { m ->
        val before = SearchRanking.fold(m.groupValues[1]).replace(" ", "")
        before.length >= 3 && SearchRanking.fold(channel).replace(" ", "").let { it.startsWith(before) || before.startsWith(it) }
    }
    return if (named != null) song(named.groupValues[2].trim(), named.groupValues[1].trim()) else song(withoutArtistPrefix(clean, channel), channel)
}

private fun YtTrack.song(title: String, artist: String) = Song(
    id = videoId,
    title = title,
    artist = artist,
    cover = thumbnail,
    coverXl = thumbnail,
    duration = durationSeconds,
    videoId = videoId,
)

/** Things that chart on the iTunes Store but aren't songs anyone wants recommended. */
private val NOVELTY = Regex("""\b(ringtone|ring tone|alarm|notification sound)\b""", RegexOption.IGNORE_CASE)

/** Clutter that video titles carry and song titles don't. */
private val TITLE_TAIL = Regex(
    """\s*[-–—:|]?\s*[(\[]?\s*\b(official\s+)?(full\s+)?(music\s+video|video\s+song|full\s+song|song\s+lyrics|with\s+lyrics|lyric(al)?\s+video|video|audio|lyrics|m/?v|visuali[sz]er|hd|4k|8k)\b\s*[)\]]?\s*$""",
    RegexOption.IGNORE_CASE,
)
private val TITLE_HEAD = Regex("""^\s*(official\s+|full\s+|lyrical\s*)+(video|song|audio)?\s*[:|]\s*""", RegexOption.IGNORE_CASE)
private val CREDITS = Regex("""\s+(prod\.?(\s+by)?|with)\s+@.*$|\s+prod\.\s.*$""", RegexOption.IGNORE_CASE)
private val BRACKETED_CLUTTER = Regex(
    """\s*[(\[][^()\[\]]*\b(official|lyrics?|lyrical|video|audio|visuali[sz]er|full song|hd|4k|8k)\b[^()\[\]]*[)\]]""",
    RegexOption.IGNORE_CASE,
)

/** "Kesariya || Official Music Video (4K)" -> "Kesariya". Never empties a title — "Video Games" stays "Video Games". */
internal fun cleanVideoTitle(raw: String): String {
    var t = TITLE_HEAD.replace(raw, "").ifBlank { raw }
    t = t.split(" || ", " | ", "｜").first().ifBlank { t }
    t = CREDITS.replace(BRACKETED_CLUTTER.replace(t, ""), "").ifBlank { t }
    repeat(3) {
        val m = TITLE_TAIL.find(t)
        if (m != null && m.range.first > 0) t = t.substring(0, m.range.first)
    }
    t = t.trim().trimEnd('-', '–', '—', ':', '|').trim()
    // "Sheila Ki Jawani" in quotes, with only clutter after them.
    Regex("""^["“'‘](.{2,})["”'’]$""").find(t)?.let { t = it.groupValues[1].trim() }
    return t.ifBlank { raw.trim() }
}

/** "Taylor Swift - Anti-Hero" by Taylor Swift -> "Anti-Hero": the artist is already shown under the title. */
internal fun withoutArtistPrefix(title: String, artist: String): String {
    if (artist.isBlank()) return title
    val m = Regex("""^\s*${Regex.escape(artist)}\s*[-–—:|]\s*(.+)$""", RegexOption.IGNORE_CASE).find(title) ?: return title
    return m.groupValues[1].trim().ifBlank { title }
}

/** YouTube's auto-generated artist channels: "Arijit Singh - Topic" -> "Arijit Singh"; "ArijitSinghVEVO" -> "ArijitSingh". */
internal fun cleanChannelName(raw: String): String = raw
    .replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
    .replace(Regex("""VEVO$"""), "")
    .trim()
    .ifBlank { raw }
