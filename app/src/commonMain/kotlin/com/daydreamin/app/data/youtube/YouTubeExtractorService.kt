package com.daydreamin.app.data.youtube

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.platform.Log
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

data class YtTrack(
    val videoId: String,
    val title: String,
    val artist: String,
    val thumbnail: String,
    val durationSeconds: Int,
    /** -1 when YouTube doesn't report it — a real popularity signal used to rank search results. */
    val viewCount: Long = -1,
)

data class YtPlaylist(
    val url: String,
    val title: String,
    val author: String,
    val thumbnail: String,
    val trackCount: Long,
)

data class WholePlaylist(val name: String, val author: String?, val tracks: List<YtTrack>)

data class ResolvedStream(
    val videoId: String,
    val streamUrl: String,
    val related: List<YtTrack>,
    val bitrateKbps: Int,
    val codec: String,
    /** The video's own details, for a song known only by its id (a shared link). */
    val track: YtTrack? = null,
)

/** Whole words only: "Alive" isn't a live version, and "Discover" isn't a cover. */
private fun isAnotherVersion(title: String): Boolean = title.lowercase().let { t -> BAD_WORDS.containsMatchIn(t) }
private val BAD_WORDS by lazy { Regex(BAD_KEYWORDS.joinToString("|", "(?<![\\p{L}\\p{N}])(", ")(?![\\p{L}\\p{N}])") { Regex.escape(it) }) }

private val BAD_KEYWORDS = listOf(
    "remix", "cover", "karaoke", "instrumental", "tribute", "mashup", "lofi", "lo-fi",
    "slowed", "reverb", "sped up", "nightcore", "parody", "bootleg", "live", "concert",
)

/**
 * On-device YouTube search + audio stream resolution via NewPipeExtractor — replaces what
 * the backend's yt-dlp/ytmusicapi calls used to do, entirely client-side.
 *
 * Speed: resolved streams are cached in memory, a song's discovered video id is remembered
 * so replaying it (or resolving it after a speculative prefetch) skips the search step
 * entirely, and concurrent requests for the same video are coalesced into one extraction.
 *
 * Recommendations: "up next" is seeded instantly from the current video's related items,
 * then quietly upgraded to YouTube Music's actual radio mix (the same algorithm behind YT
 * Music's "Start Radio" — audio/listening-based, not just "other uploads of this video")
 * once that finishes, without blocking playback start.
 */
object YouTubeExtractorService {

    private val service get() = ServiceList.YouTube

    /** [whole]: its link has been seen to reach the end of the song — see [WholeStreams]. */
    private data class CacheEntry(val stream: ResolvedStream, val atMs: Long, val whole: Boolean = false)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlight = ConcurrentHashMap<String, Deferred<ResolvedStream>>()

    /** googlevideo URLs expire; don't hand out a stale one. Exposed so [com.daydreamin.app.player.PlayerController]
     *  can apply the same freshness window to items it's already pre-buffered into the player's
     *  own playlist — a cache entry here going stale doesn't help an already-built MediaItem
     *  whose URI was baked in at prepare time; that needs its own, separate refresh. */
    const val STREAM_CACHE_TTL_MS = 20 * 60 * 1000L

    /** Only Opus audio when YouTube has it — set by the desktop app, whose player decodes Opus. */
    @Volatile var opusOnly: Boolean = false

    // Once a cache entry is within this long of expiring, a read still serves it (it's not
    // stale *yet*) but also kicks off a silent background re-resolve — so by the time it's
    // actually needed, there's already a fresh one, instead of only discovering the expiry at
    // the moment something tries to stream from the now-dead URL.
    private val refreshMarginMs = 3 * 60 * 1000L
    private val refreshing = ConcurrentHashMap.newKeySet<String>()

    /** "artist|title" -> videoId, so a repeat or speculative resolve skips the search hop. */
    private val songKeyToVideoId = ConcurrentHashMap<String, String>()

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * [country] matters for everything YouTube returns — search ranking, radio mixes, trending.
     * Without it the extractor defaults to Great Britain, so every result was UK-regioned.
     */
    fun init(country: String) {
        NewPipe.init(
            NewPipeDownloader(),
            Localization(java.util.Locale.getDefault().language.ifBlank { "en" }, country),
            ContentCountry(country),
        )
    }

    /** What's trending in music on YouTube in this region right now (YouTube Charts). */
    suspend fun trendingMusic(limit: Int = 30): List<YtTrack> = withContext(Dispatchers.IO) {
        runCatching {
            val kiosk = service.kioskList.getExtractorById("trending_music", null)
            kiosk.fetchPage()
            kiosk.initialPage.items
                .filterIsInstance<StreamInfoItem>()
                .filter { it.duration in 60..600 } // songs, not shorts or hour-long compilations
                .take(limit)
                .mapNotNull { it.toYtTrack() }
        }.onFailure { Log.w("YtExtract", "trendingMusic failed: ${it.message}") }
            .getOrDefault(emptyList())
    }

    /** Fire-and-forget warm-up for a video we already know we'll likely play soon. */
    fun prefetch(videoId: String) {
        if (videoId.isBlank() || isFresh(videoId)) return
        backgroundScope.launch { runCatching { resolveVideoId(videoId) } }
    }

    /** Fire-and-forget warm-up for an iTunes-sourced song with no known video id yet — e.g. the top of a freshly loaded list. */
    fun prefetchSong(artist: String, title: String, seconds: Int = 0) {
        val key = songKey(artist, title) + (if (seconds > 0) "|$seconds" else "")
        val known = songKeyToVideoId[key]
        if (known != null) {
            prefetch(known)
            return
        }
        backgroundScope.launch { runCatching { resolveForSong(artist, title, seconds) } }
    }

    /** Drops any cached stream for this song so the next resolve extracts a fresh URL — for when a
     *  URL we handed out turned out not to work (HTTP 403/404/410) despite being inside the TTL.
     *  Covers both the song's own [videoId] and whatever id an artist/title search mapped it to. */
    fun invalidateStream(artist: String, title: String, videoId: String?) {
        videoId?.let { cache.remove(it) }
        songKey(artist, title).let { base -> songKeyToVideoId.filterKeys { it == base || it.startsWith("$base|") }.values.forEach { cache.remove(it) } }
    }

    /** Drops every cached stream URL. They're signed for the IP address that fetched them, so after
     *  a network change (mobile data ↔ Wi-Fi) the server refuses all of them at once. */
    fun invalidateAllStreams() {
        cache.clear()
    }

    private fun isFresh(videoId: String) = cache[videoId]?.let { System.currentTimeMillis() - it.atMs < STREAM_CACHE_TTL_MS } == true

    /**
     * Throws with a real message on failure instead of swallowing it — callers surface
     * [Throwable.message] to the user. Not every search result actually has a usable audio
     * stream (region locks, age restriction, a video with no audio-only rendition, etc.) — on
     * failure this tries the next-best search candidate instead of giving up on the first one.
     */
    suspend fun resolveForSong(artist: String, title: String, seconds: Int = 0, not: String? = null): ResolvedStream = withContext(Dispatchers.IO) {
        val key = songKey(artist, title) + (if (seconds > 0) "|$seconds" else "")
        val knownVideoId = songKeyToVideoId[key]
        if (knownVideoId != null) {
            val cached = runCatching { resolveVideoId(knownVideoId) }
            if (cached.isSuccess) return@withContext cached.getOrThrow()
            songKeyToVideoId.remove(key, knownVideoId) // that id turned out to be dead — forget it and search fresh
        }

        val candidates = findVideoIdCandidates(artist, title, seconds).filter { it != not && !isDead(it) }
        if (candidates.isEmpty()) throw IllegalStateException("No YouTube match found for \"$artist - $title\".")

        var lastError: Throwable? = null
        for (candidateId in candidates) {
            val result = runCatching { resolveVideoId(candidateId) }
            if (result.isSuccess) {
                songKeyToVideoId[key] = candidateId
                return@withContext result.getOrThrow()
            }
            lastError = result.exceptionOrNull()
        }
        throw lastError ?: IllegalStateException("No playable YouTube stream found for \"$artist - $title\".")
    }

    /** The video [song] plays from, as far as that's known by now. */
    fun knownVideoId(song: Song): String? = song.videoId?.takeIf { it.isNotBlank() && !isDead(it) }
        ?: songKeyToVideoId[songKey(song.artist, song.title) + (if (song.duration > 0) "|${song.duration}" else "")]

    /** Uploads YouTube won't let anyone play without signing in, or has taken down: not asked for again this session. */
    private val dead = ConcurrentHashMap<String, Long>()
    fun isDead(videoId: String): Boolean = dead[videoId]?.let { System.currentTimeMillis() - it < 6 * 60 * 60_000L } == true

    /** [maxAgeMs]: how old a cached URL may be and still be handed out (the downloader asks for a fresh one on a retry). */
    suspend fun resolveVideoId(videoId: String, maxAgeMs: Long = STREAM_CACHE_TTL_MS): ResolvedStream {
        cache[videoId]?.let { entry ->
            val age = System.currentTimeMillis() - entry.atMs
            if (age < minOf(maxAgeMs, STREAM_CACHE_TTL_MS)) {
                if (age > STREAM_CACHE_TTL_MS - refreshMarginMs) refreshInBackground(videoId)
                return entry.stream
            }
        }

        if (isDead(videoId)) throw IllegalStateException("$videoId can't be played")

        // Coalesce concurrent requests for the same video (e.g. a prefetch racing the user
        // actually tapping Next) into a single extraction instead of doing it twice.
        val deferred = inFlight.computeIfAbsent(videoId) {
            backgroundScope.async { extractStream(videoId) }
        }
        try {
            val result = deferred.await()
            // (Not over a link that's already been checked, should one have landed meanwhile.)
            cache.compute(videoId) { _, now -> if (now?.whole == true && now.stream.streamUrl != result.streamUrl && now.atMs > System.currentTimeMillis() - 60_000) now else CacheEntry(result, System.currentTimeMillis()) }
            backgroundScope.launch { wholeStream(videoId, result) }
            return result
        } finally {
            inFlight.remove(videoId, deferred)
        }
    }

    // ---- links that stop partway

    /** Links given out, and the video each is for, so a player holding only the link can ask for a better one. */
    private val issued = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 400
    }
    private val checking = ConcurrentHashMap<String, Deferred<ResolvedStream?>>()

    /**
     * YouTube often answers with a link that serves only about the first minute of a song and refuses
     * the rest (HTTP 403); asking again usually gives one that serves all of it. So every link is
     * checked in the background as soon as it's handed out (by asking for its last bytes), and one
     * that stops short is replaced here before playback gets that far. Null when none could be had.
     */
    private suspend fun wholeStream(videoId: String, first: ResolvedStream?): ResolvedStream? {
        cache[videoId]?.takeIf { it.whole && it.stream.streamUrl != first?.streamUrl }?.let { return it.stream }
        val deferred = checking.computeIfAbsent(videoId) {
            backgroundScope.async {
                var candidate = first
                for (attempt in 0 until LINK_ATTEMPTS) {
                    val stream = candidate ?: runCatching { extractStream(videoId) }.getOrNull()
                    candidate = null
                    if (stream != null && reachesEnd(stream.streamUrl)) {
                        cache[videoId] = CacheEntry(stream, System.currentTimeMillis(), whole = true)
                        if (attempt > 0) Log.d("YtExtract", "$videoId: found a link to the whole song on try ${attempt + 1}")
                        return@async stream
                    }
                }
                Log.w("YtExtract", "$videoId: every link stopped short")
                null
            }
        }
        return try { deferred.await() } finally { checking.remove(videoId, deferred) }
    }

    private fun reachesEnd(url: String): Boolean {
        val size = Regex("[?&]clen=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull() ?: return true
        val request = okhttp3.Request.Builder().url(url).header("Range", "bytes=${size - 2}-${size - 1}").header("User-Agent", USER_AGENT).build()
        // A connection problem says nothing about the link: only a refusal does.
        return runCatching { com.daydreamin.app.data.remote.NetworkModule.http.newBuilder().callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build().newCall(request).execute().use { it.code != 403 && it.code != 410 } }.getOrDefault(true)
    }

    /**
     * [refused] answered 403 or 410: a link to exactly the same audio file that does work, so whoever is
     * reading it can carry on from the same byte. Null if there isn't one. Blocks; never call it on the main thread.
     */
    fun replacementFor(refused: String): String? {
        val videoId = synchronized(issued) { issued[refused] } ?: return null
        val fresh = kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(25_000) { wholeStream(videoId, cache[videoId]?.stream?.takeIf { it.streamUrl != refused }) } } ?: return null
        fun part(url: String, name: String) = Regex("[?&]$name=([^&]+)").find(url)?.groupValues?.get(1)
        val same = part(refused, "itag") == part(fresh.streamUrl, "itag") && part(refused, "clen") == part(fresh.streamUrl, "clen")
        return fresh.streamUrl.takeIf { same && it != refused }
    }

    private const val LINK_ATTEMPTS = 6

    /** Fire-and-forget: re-extracts [videoId] and updates the cache entry, without making the
     *  caller that triggered this (still holding a perfectly valid, not-yet-expired URL) wait
     *  for it. Coalesced against [inFlight] the same as a normal resolve, and guarded so a
     *  video already being refreshed doesn't get a second redundant refresh queued behind it. */
    private fun refreshInBackground(videoId: String) {
        if (!refreshing.add(videoId)) return
        backgroundScope.launch {
            try {
                val deferred = inFlight.computeIfAbsent(videoId) { backgroundScope.async { extractStream(videoId) } }
                val result = runCatching { deferred.await() }
                inFlight.remove(videoId, deferred)
                result.onSuccess { cache[videoId] = CacheEntry(it, System.currentTimeMillis()); wholeStream(videoId, it) }
                    .onFailure { Log.w("YtExtract", "background refresh failed for $videoId: ${it.message}") }
            } finally {
                refreshing.remove(videoId)
            }
        }
    }

    /**
     * The real YouTube Music radio mix for [videoId] — same mechanism as YT Music's "Start
     * Radio" (playlist id `RDAMVM<videoId>`), a proper recommendation queue rather than a
     * plain "related videos" list. Called separately from stream resolution so a slow/failed
     * radio fetch never delays audio actually starting.
     *
     * [excludeKeys] lets a caller exclude normalized titles it already knows about — e.g. the
     * user's recent play history, so "recommendations" don't just replay what you heard 10
     * minutes ago. If the mix comes back thin after filtering (an obscure seed can return very
     * few real matches), it's padded out with an artist search.
     */
    suspend fun fetchRadioMix(videoId: String, seedTitle: String, seedArtist: String = "", excludeKeys: Set<String> = emptySet()): List<YtTrack> = withContext(Dispatchers.IO) {
        val primary = runCatching {
            val mixUrl = "https://www.youtube.com/watch?v=$videoId&list=RDAMVM$videoId"
            val extractor = service.getPlaylistExtractor(mixUrl)
            extractor.fetchPage()
            extractor.initialPage.items
                .filterIsInstance<StreamInfoItem>()
                .mapNotNull { it.toYtTrack() }
        }.onFailure { Log.w("YtExtract", "radio mix fetch failed for $videoId: ${it.message}") }
            .getOrDefault(emptyList())
            .cleanForRecommendation(seedTitle, excludeKeys)

        if (primary.size >= 8 || seedArtist.isBlank()) return@withContext primary

        // Thin mix (common for obscure/niche seeds) — pad it out with more from the same artist.
        val padding = runCatching { rawSearch(seedArtist, musicFilter = true) }
            .getOrDefault(emptyList())
            .mapNotNull { it.toYtTrack() }
            .cleanForRecommendation(seedTitle, excludeKeys + primary.map { normalizeTitleForDedup(it.title) })

        primary + padding
    }

    private fun extractStream(videoId: String): ResolvedStream {
        try {
            val info = StreamInfo.getInfo(service, "https://www.youtube.com/watch?v=$videoId")
            // Only plain progressive files, and only the video's original audio: videos dubbed
            // into several languages (or with an audio-description track) list those as extra
            // streams, and "highest bitrate" alone could land on one of them.
            val playable = info.audioStreams.orEmpty()
                .filter { !it.content.isNullOrBlank() && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            val original = playable.filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
                // The desktop player decodes Opus itself; it gets Opus whenever YouTube has it (it nearly always does).
                .let { streams -> if (opusOnly) streams.filter { it.format?.name?.contains("OPUS", ignoreCase = true) == true }.ifEmpty { streams } else streams }
            // Highest bitrate wins (in practice Opus ~160 kbps, the best YouTube serves without
            // Premium); Opus is more efficient than AAC per bit, so it breaks ties
            // (and near-ties — a couple kbps apart is noise, not a real quality difference).
            val audio = original.ifEmpty { playable }
                .maxWithOrNull(
                    compareBy<org.schabi.newpipe.extractor.stream.AudioStream> { it.averageBitrate.coerceAtLeast(0) / 16 }
                        .thenBy { if (it.format?.name?.contains("OPUS", ignoreCase = true) == true) 1 else 0 }
                )
                ?: throw IllegalStateException("YouTube video $videoId has no audio stream.")

            val related = info.relatedItems.orEmpty()
                .filterIsInstance<StreamInfoItem>()
                .mapNotNull { it.toYtTrack() }
                .cleanForRecommendation(seedTitle = info.name)

            synchronized(issued) { issued[audio.content!!] = videoId }
            return ResolvedStream(
                videoId = videoId,
                streamUrl = audio.content!!,
                related = related,
                bitrateKbps = audio.averageBitrate.coerceAtLeast(0),
                codec = audio.format?.name ?: audio.codec ?: "unknown",
                track = YtTrack(videoId, info.name, info.uploaderName ?: "Unknown", "https://i.ytimg.com/vi/$videoId/hqdefault.jpg", info.duration.toInt().coerceAtLeast(0)),
            )
        } catch (e: Exception) {
            if (e is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException) dead[videoId] = System.currentTimeMillis()
            Log.e("YtExtract", "resolveVideoId($videoId) failed: ${e.javaClass.simpleName}: ${e.message}", e)
            throw IllegalStateException("Extraction failed: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    suspend fun search(query: String, limit: Int = 25): List<YtTrack> = withContext(Dispatchers.IO) {
        val official = runCatching { rawSearch(query, musicFilter = true) }
            .onFailure { Log.w("YtExtract", "search($query) without YouTube Music: ${it.message?.take(80)}") }.getOrDefault(emptyList())
        // YouTube Music not answering: its songs are on YouTube too.
        val found = official.ifEmpty { runCatching { rawSearch(query, musicFilter = false).filter { it.duration in 50..900 } }.onFailure { Log.e("YtExtract", "search($query) failed", it) }.getOrDefault(emptyList()) }
        found.take(limit).mapNotNull { it.toYtTrack() }
    }

    /** Search results, and the spelling YouTube would have used if it thinks yours was off. */
    class Found(val tracks: List<YtTrack>, val correction: String?)

    /** YouTube Music's songs for [query]. Unlike [search], a failure throws rather than looking like "nothing found". */
    suspend fun searchSongs(query: String): Found = withContext(Dispatchers.IO) {
        if (System.currentTimeMillis() < musicRestsUntil) throw java.io.IOException("YouTube Music isn't answering right now")
        try {
            find(query, YoutubeSearchQueryHandlerFactory.MUSIC_SONGS).also { musicRestsUntil = 0 }
        } catch (e: Exception) {
            // Refused (a web page instead of an answer, or "too many requests"): asking again at once
            // only makes that last longer, so searches do without it for a minute.
            if (e is org.schabi.newpipe.extractor.exceptions.ExtractionException) musicRestsUntil = System.currentTimeMillis() + 60_000
            throw e
        }
    }
    @Volatile private var musicRestsUntil = 0L

    /**
     * Every video YouTube has for [query]: songs outside the official catalog, videos titled with a
     * line of lyrics, and how many people watched each, which is what tells a hit from a namesake.
     */
    suspend fun searchVideos(query: String): Found = withContext(Dispatchers.IO) { find(query, YoutubeSearchQueryHandlerFactory.VIDEOS) }

    private fun find(query: String, filter: String): Found {
        val extractor = service.getSearchExtractor(service.searchQHFactory.fromQuery(query, listOf(filter), ""))
        extractor.fetchPage()
        val tracks = extractor.initialPage.items.filterIsInstance<StreamInfoItem>().filterNot { it.isShortFormContent }.mapNotNull { it.toYtTrack() }
        return Found(tracks, runCatching { extractor.searchSuggestion }.getOrNull()?.takeIf { it.isNotBlank() })
    }

    /** Playlists for the search's Playlists tab. Throws if they couldn't be looked up. */
    suspend fun searchPlaylists(query: String, limit: Int = 20): List<YtPlaylist> = findPlaylists(query).take(limit)

    /** YouTube Music's playlists, or YouTube's own when that's not answering. */
    suspend fun findPlaylists(query: String): List<YtPlaylist> = withContext(Dispatchers.IO) {
        fun ask(filter: String): List<YtPlaylist> {
            val extractor = service.getSearchExtractor(service.searchQHFactory.fromQuery(query, listOf(filter), ""))
            extractor.fetchPage()
            return extractor.initialPage.items.filterIsInstance<PlaylistInfoItem>().map {
                YtPlaylist(url = it.url, title = it.name, author = it.uploaderName ?: "YouTube", thumbnail = it.thumbnails.lastOrNull()?.url.orEmpty(), trackCount = it.streamCount)
            }
        }
        val all = backgroundScope.async { runCatching { ask(YoutubeSearchQueryHandlerFactory.PLAYLISTS) } }
        val music: Deferred<List<YtPlaylist>>? = if (System.currentTimeMillis() < musicRestsUntil) null else backgroundScope.async {
            runCatching { ask(YoutubeSearchQueryHandlerFactory.MUSIC_PLAYLISTS) }
                .onFailure { if (it is org.schabi.newpipe.extractor.exceptions.ExtractionException) musicRestsUntil = System.currentTimeMillis() + 60_000 }.getOrDefault(emptyList())
        }
        val official: List<YtPlaylist> = if (music == null) emptyList() else kotlinx.coroutines.withTimeoutOrNull(2_000) { music.await() }.orEmpty()
        official.ifEmpty { all.await().getOrThrow() }
    }

    /** A whole playlist, page after page, with its name and owner. Throws if it can't be read (private, deleted). */
    suspend fun fetchWholePlaylist(playlistUrl: String, limit: Int = 1_000): WholePlaylist = withContext(Dispatchers.IO) {
        val extractor = service.getPlaylistExtractor(playlistUrl)
        extractor.fetchPage()
        val tracks = mutableListOf<YtTrack>()
        var page = extractor.initialPage
        while (true) {
            tracks += page.items.filterIsInstance<StreamInfoItem>().mapNotNull { it.toYtTrack() }
            if (tracks.size >= limit || !page.hasNextPage()) break
            page = extractor.getPage(page.nextPage)
        }
        WholePlaylist(extractor.name, runCatching { extractor.uploaderName }.getOrNull(), tracks.take(limit))
    }

    suspend fun fetchPlaylistTracks(playlistUrl: String, limit: Int = 50): List<YtTrack> = withContext(Dispatchers.IO) {
        runCatching {
            val extractor = service.getPlaylistExtractor(playlistUrl)
            extractor.fetchPage()
            extractor.initialPage.items
                .filterIsInstance<StreamInfoItem>()
                .take(limit)
                .mapNotNull { it.toYtTrack() }
        }.onFailure { Log.e("YtExtract", "fetchPlaylistTracks($playlistUrl) failed", it) }
            .getOrDefault(emptyList())
    }

    /** Ranked candidate video ids for [artist]/[title] — clean (non-remix/live/etc.) matches first, so a failed extraction on the top pick falls through to the next-best rather than giving up. */
    /**
     * Uploads of this very song, closest first: YouTube Music's and YouTube's own, each checked against
     * the title, artist and length ([com.daydreamin.app.data.repository.SearchRanking.standsInFor]).
     * It used to take whatever the search gave next, which could be another song by the same artist.
     */
    private fun findVideoIdCandidates(artist: String, title: String, seconds: Int): List<String> {
        val query = "$artist $title".trim()
        var searchError: Throwable? = null
        fun look(music: Boolean): List<YtTrack> = runCatching { rawSearch(query, musicFilter = music).mapNotNull { it.toYtTrack() } }
            .onFailure { searchError = it; Log.w("YtExtract", "looking for '$query' (music=$music) failed: ${it.message?.take(90)}") }
            .getOrDefault(emptyList())
        fun fitting(found: List<YtTrack>) = found.map { it to com.daydreamin.app.data.repository.SearchRanking.standsInFor(title, artist, seconds, it) }.filter { it.second > 0 }
        // (The catalog's own recording before a music video, which may open with a scene or stop for one.)
        val matches = (fitting(look(music = true)).map { it.first to it.second + 0.7 } + fitting(look(music = false))).sortedByDescending { it.second }.map { it.first }.distinctBy { it.videoId }
        if (matches.isEmpty()) {
            // A search that failed (offline, timeout, refused) isn't a song that doesn't exist: say which.
            searchError?.let { throw it }
            Log.w("YtExtract", "no upload of '$query' (${seconds}s) found")
        }
        return matches.map { it.videoId }.take(5)
    }

    private fun rawSearch(query: String, musicFilter: Boolean): List<StreamInfoItem> {
        if (musicFilter && System.currentTimeMillis() < musicRestsUntil) return emptyList()
        val filters = if (musicFilter) listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS) else emptyList()
        val handler = service.searchQHFactory.fromQuery(query, filters, "")
        val extractor = service.getSearchExtractor(handler)
        try {
            extractor.fetchPage()
        } catch (e: org.schabi.newpipe.extractor.exceptions.ExtractionException) {
            if (musicFilter) musicRestsUntil = System.currentTimeMillis() + 60_000
            throw e
        }
        return extractor.initialPage.items.filterIsInstance<StreamInfoItem>()
    }

    private fun StreamInfoItem.toYtTrack(): YtTrack? {
        val videoId = extractVideoId(url) ?: return null
        return YtTrack(
            videoId = videoId,
            title = name,
            artist = uploaderName ?: "Unknown",
            thumbnail = thumbnails.firstOrNull()?.url.orEmpty(),
            durationSeconds = duration.toInt().coerceAtLeast(0),
            viewCount = viewCount,
        )
    }

    /**
     * YouTube's "related" list (and, occasionally, the radio mix) is often partly reposts of
     * the exact same song — different uploads of the same official audio, or the seed track
     * itself — plus the odd karaoke/live/instrumental version nobody asked for. Collapse and
     * filter those out so "Up Next" is actually a variety of real songs. [excludeKeys] are
     * pre-normalized titles the caller wants kept out entirely (e.g. recent play history).
     */
    private fun List<YtTrack>.cleanForRecommendation(seedTitle: String, excludeKeys: Set<String> = emptySet()): List<YtTrack> {
        val seedKey = normalizeTitleForDedup(seedTitle)
        val seen = mutableSetOf<String>()
        val result = mutableListOf<YtTrack>()
        for (item in this) {
            val key = normalizeTitleForDedup(item.title)
            if (key.isBlank() || key == seedKey) continue
            if (key in excludeKeys) continue
            if (!seen.add(key)) continue
            if (isAnotherVersion(item.title)) continue
            result.add(item)
        }
        return result
    }

    /** Public so callers (e.g. history-based exclusion) can build comparable keys the same way. */
    fun normalizeTitleForDedup(title: String): String {
        var t = title.lowercase()
        t = Regex("""\(.*?\)""").replace(t, "")
        t = Regex("""\[.*?]""").replace(t, "")
        t = Regex("""\b(official)?\s*(video|audio|music video|lyric video|visualizer)\b""").replace(t, "")
        // Letters of every script: a Hindi title used to come out empty, and the song was dropped.
        t = Regex("""[^\p{L}\p{N}\p{M}]""").replace(t, "")
        return t.ifEmpty { title.trim().lowercase() }
    }

    private fun songKey(artist: String, title: String) = "${artist.trim().lowercase()}|${title.trim().lowercase()}"

    private fun extractVideoId(url: String?): String? {
        if (url == null) return null
        val marker = "watch?v="
        val idx = url.indexOf(marker)
        if (idx == -1) return url.substringAfterLast('/').takeIf { it.isNotBlank() }
        return url.substring(idx + marker.length).substringBefore('&')
    }
}
