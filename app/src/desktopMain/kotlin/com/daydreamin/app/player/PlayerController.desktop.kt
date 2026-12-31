package com.daydreamin.app.player

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.download.Downloads
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.repository.toSong
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.youtube.ResolvedStream
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.platform.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.Executors

private const val TAG = "PlaybackTiming"
private const val EARLY_SKIP_MIN_MS = 1_500L
private const val EARLY_SKIP_MAX_MS = 30_000L

/** A song ready to play: its audio and, when it came from YouTube, the stream details. */
private class Loaded(val deck: Deck, val resolved: ResolvedStream?, val quality: String)

/**
 * The desktop player. Same behaviour as Android's — Up Next filled from the song's radio, history
 * and play counts, likes and skips teaching the recommender, picking up where you left off, the
 * next song lined up while this one plays (gapless, or crossfaded when a song ends on its own),
 * and a song whose connection drops carrying on from the same spot once it's back — with
 * [AudioEngine] in place of Media3.
 *
 * All of the state below is only touched on one thread ([scope]); the engine reports in from its
 * mixer thread by posting to it.
 */
actual object PlayerController {
    private val scope = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor { Thread(it, "player").apply { isDaemon = true } }.asCoroutineDispatcher())

    private val _meta = MutableStateFlow(PlaybackMeta())
    actual val meta: StateFlow<PlaybackMeta> = _meta
    private val _progress = MutableStateFlow(PlaybackProgress())
    actual val progress: StateFlow<PlaybackProgress> = _progress

    private val engine by lazy { AudioEngine(engineListener) }
    private var started = false

    private val backStack = ArrayDeque<Song>()
    /** Bumped by every new song; work still in flight for an older one checks it and gives up. */
    private var playRequest = 0
    /** The playing deck's song, by deck key. */
    private val deckSongs = HashMap<String, Song>()
    private var deckCounter = 0L
    /** The song lined up after this one, and what it took to load it. */
    private var preparedFor: String? = null
    private var preparedQuality: String? = null
    private var preparedVideo: String? = null
    private var prepareRequest = 0
    /** Restored or stopped: where to start when play is pressed (there's no deck yet). */
    private var pendingStartMs: Long? = null
    /**
     * Songs in a row that didn't really play: couldn't load, kept cutting out, or were moved past
     * within seconds without you asking. At three the player stops and says so, instead of racing
     * through the queue. Back to 0 once a song has played for a while, or when you pick something.
     */
    private var troubleInARow = 0
    /** Something was added to Up Next by hand since this song started: its radio mustn't replace that. */
    private var queueTouched = false
    /** The next transition is a skip you asked for (it doesn't count as trouble). */
    private var userSkip = false

    private val json = Json { ignoreUnknownKeys = true }

    // ---- volume (desktop only: phones have their own volume buttons)

    private val settings = java.util.prefs.Preferences.userRoot().node("daydreamin")
    private val _volume = MutableStateFlow(settings.getFloat("volume", 1f).coerceIn(0f, 1f))
    /** The volume slider's position, 0–1. */
    val volume: StateFlow<Float> = _volume

    /** For development: plays without a sound, leaving the volume setting alone. */
    var silent = false

    fun setVolume(level: Float) {
        val v = level.coerceIn(0f, 1f)
        _volume.value = v
        // Loudness is heard on a curve: squaring the slider makes its middle sound like the middle.
        engine.volume = v * v
        settings.putFloat("volume", v)
    }

    actual val wantsToPlay: Boolean get() = _meta.value.isPlaying

    actual suspend fun awaitReady() { ensureConnected() }

    actual fun ensureConnected() {
        scope.launch {
            if (started) return@launch
            started = true
            val prefs = AppGraph.prefs
            // (Playing in step with another device, both cross over as that one does.)
            launch { prefs.crossfadeSeconds.combine(Followed.fadeMs) { own, theirs -> theirs ?: (own * 1000L) }.collect { engine.crossfadeMs = it } }
            launch { prefs.equalizerPreset.collect { engine.eqPreset = EqPreset.fromLabel(it) } }
            launch { prefs.audioNormalization.collect { engine.boost = it } }
            engine.volume = if (silent) 0f else _volume.value * _volume.value
            restore()
            tick()
        }
    }

    /** The app is closing: save where playback is (waits up to a second for it), then stop the sound. */
    actual fun disconnect() {
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(1_000) { kotlinx.coroutines.withContext(scope.coroutineContext) { persistNow() } }
        }
        engine.stop()
    }

    actual suspend fun warmUp(song: Song) {
        // Resolving it now means tapping it starts without the lookup.
        if (Downloads.isDownloaded(song.playId)) return
        runCatching { AppGraph.repository.resolveStream(song) }
    }

    // ---- choosing what plays

    actual fun playSong(song: Song, queueContext: List<Song>, autoFillQueue: Boolean, entry: Entry?) {
        scope.launch { troubleInARow = 0; round.newList(); startSong(song, queueContext.distinctBy { it.playId }.filterNot { it.playId == song.playId }, autoFillQueue, startMs = 0L, entry = entry) }
    }

    /** How the song that's loading comes in, when it plays in step with another device. */
    @Volatile private var entry: Entry? = null
    @Volatile private var loading = false
    private val round = GoingRound()
    @Volatile private var gaveUp: String? = null
    actual val gaveUpOn: String? get() = gaveUp

    actual fun hold(entry: Entry): Boolean { if (!loading) return false; this.entry = entry; return true }

    private suspend fun startSong(song: Song, upNext: List<Song>, autoFillQueue: Boolean, startMs: Long, recordPlay: Boolean = true, entry: Entry? = null, wasPlayed: Boolean = true) {
        this.entry = entry; loading = true; recovering = false
        if (gaveUp == song.playId) gaveUp = null
        val previous = _meta.value.currentSong
        if (previous != null && previous.playId != song.playId) backStack.addLast(previous)
        val queue = if (wasPlayed && previous != null && previous.playId != song.playId) round.left(previous, upNext, _meta.value.repeatMode == RepeatMode.ALL) else upNext
        val request = ++playRequest
        queueTouched = false
        earlyEnds.clear()
        // The song you're leaving stops now, not when the new one has loaded.
        engine.stop()
        dropPrepared()
        pendingStartMs = null
        _meta.update { it.copy(currentSong = song, isBuffering = true, isPlaying = true, queue = queue, error = null, streamQuality = null) }
        _progress.value = PlaybackProgress(positionMs = startMs, durationMs = song.durationMs())
        if (recordPlay) recordStart(song)
        persistSoon()

        val loaded = load(song, startMs, request) ?: run { if (request == playRequest) loading = false; return }
        if (request != playRequest) { loaded.deck.close(); return }
        // (In step with another device, but that one isn't playing yet: ready, and waiting for it.)
        val how = this.entry.also { this.entry = null }
        val plays = how?.plays?.invoke() != false
        loading = false
        // Loaded: from here the engine itself reports any wait for audio (a slow connection).
        _meta.update { it.copy(streamQuality = loaded.quality, isPlaying = plays, isBuffering = false) }
        engine.play(loaded.deck, hold = !plays, startsIn = how?.startsIn)
        _progress.update { it.copy(positionMs = loaded.deck.startMs, durationMs = loaded.deck.durationMs) }
        // The seek bar moved while it loaded: go there now.
        pendingStartMs?.let { pendingStartMs = null; seekTo(it) }

        if (queue.isEmpty() && autoFillQueue) {
            val upNext = loaded.resolved?.related.orEmpty().map { it.toSong() }.filterNot { it.playId == song.playId }
            if (upNext.isNotEmpty()) _meta.update { it.copy(queue = upNext) }
            fillWithRadio(song, loaded.resolved?.videoId ?: Downloads.downloadedSong(song.playId)?.videoId)
        }
        prepareNext()
        persistNow()
    }

    /** Up Next from YouTube Music's radio for [song], in the background; lands only if it's still playing. */
    private fun fillWithRadio(song: Song, videoId: String?, continuing: Boolean = false) {
        scope.launch {
            // A chart song doesn't know its video yet: look it up. (Up Next used to stay empty then, and the music stopped.)
            val id = videoId ?: withContext(Dispatchers.IO) { AppGraph.repository.resolveStream(song).getOrNull()?.videoId }
            var radio = if (id == null) emptyList() else runCatching { buildRadioQueue(song, id, continuing) }.getOrDefault(emptyList())
            Log.d(TAG, "up next for '${song.title}': ${radio.size} tracks from its radio")
            // No connection: carry on with the downloads.
            if (radio.isEmpty() && _meta.value.queue.isEmpty()) radio = Downloads.items.value.values.map { it.song }.filter { it.playId != song.playId && Downloads.isDownloaded(it.playId) }.shuffled()
            // (Only if nothing was queued by hand while this was being put together.)
            if (radio.isNotEmpty() && _meta.value.currentSong?.playId == song.playId && !queueTouched) {
                _meta.update { it.copy(queue = radio) }
                prepareNext()
                persistNow()
            }
        }
    }

    /**
     * Gets [song]'s audio ready from [startMs]: the downloaded file if there is one, otherwise a
     * fresh YouTube stream. Waits out a dropped connection rather than failing the song; returns
     * null (having dealt with it) if this request was overtaken or the song can't be played.
     */
    private suspend fun load(song: Song, startMs: Long, request: Int): Loaded? {
        var waitedForNetwork = false
        var triesOnline = 0
        while (true) {
            if (request != playRequest) return null
            try {
                return openDeck(song) { entry?.atMs?.invoke(0) ?: startMs }
            } catch (e: Throwable) {
                if (request != playRequest) return null
                // Connected, and still failing the same way: it is this song. (This used to wait for a
                // connection forever, with the song never starting and nothing moving on.)
                if (isNetworkError(e) && (noConnection(e) || ++triesOnline < 4)) {
                    // Not this song's fault — skipping would just fail the next one too. Keep trying.
                    if (!waitedForNetwork) {
                        Log.w(TAG, "no connection for '${song.title}': ${e.message} — waiting")
                        _meta.update { it.copy(error = "Waiting for a connection…", isBuffering = true) }
                        waitedForNetwork = true
                    }
                    if (e is StreamExpiredException) YouTubeExtractorService.invalidateAllStreams()
                    delay(if (triesOnline <= 1) 800L else 3_000L)
                    continue
                }
                failed(song, e)
                return null
            }
        }
    }

    private suspend fun openDeck(song: Song, startAt: () -> Long): Loaded {
        val file = Downloads.fileFor(song.playId)
        if (file != null) {
            val source = FileByteSource(file)
            val header = withContext(Dispatchers.IO) { readWebmHeader(source) }
            return Loaded(newDeck(song, source, header, startAt()), null, "Downloaded")
        }
        val resolved = AppGraph.repository.resolveStream(song).getOrThrow()
        AppGraph.appScope.launch { TasteProfile.rememberVideoId(song, resolved.videoId) }
        val source = HttpByteSource(resolved.streamUrl)
        val header = withContext(Dispatchers.IO) { readWebmHeader(source) }
        val codec = resolved.codec.uppercase().removePrefix("WEBMA_").removePrefix("M4A_").replace("WEBM ", "")
        return Loaded(newDeck(song, source, header, startAt()), resolved, "$codec · ${resolved.bitrateKbps} kbps")
    }

    private fun newDeck(song: Song, source: ByteSource, header: WebmHeader, startMs: Long): Deck {
        val key = "${++deckCounter}"
        synchronized(deckSongs) { deckSongs[key] = song }
        return Deck(key, source, header, startMs)
    }

    private fun songOf(deck: Deck): Song? = synchronized(deckSongs) { deckSongs[deck.key] }

    private fun isNetworkError(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { it is IOException || it is UnknownHostException } &&
            generateSequence(e) { it.cause }.none { it.message?.contains("no audio", ignoreCase = true) == true }

    /** Nothing could be reached at all, as opposed to YouTube answering and refusing. */
    private fun noConnection(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
        it is UnknownHostException || it is java.net.ConnectException || it is java.net.NoRouteToHostException || it is java.net.SocketTimeoutException || it.message?.contains("connection dropped (test)") == true
    }

    /** The song itself can't be played (removed, region-locked, no audio): say so and move on — but not in an endless loop. */
    private fun failed(song: Song, e: Throwable) {
        Log.w(TAG, "can't play '${song.title}': ${e.message}")
        _meta.update { it.copy(error = "Couldn't play \"${song.title}\" right now", isBuffering = false) }
        gaveUp = song.playId
        if (++troubleInARow >= 3) { halt("3 songs in a row wouldn't play"); return }
        if (_meta.value.queue.isEmpty()) { _meta.update { it.copy(isPlaying = false) }; return }
        // On to the next one — unless you paused, or picked something else, in the meantime.
        val request = playRequest
        scope.launch { delay(1_500); if (request == playRequest && _meta.value.isPlaying) advance(userInitiated = false, wasPlayed = false) }
    }

    /** Too many songs in a row wouldn't play: stop, and say so, rather than skipping on and on. */
    private fun halt(reason: String) {
        Log.w(TAG, "stopping playback: $reason")
        playRequest++
        engine.stop()
        dropPrepared()
        pendingStartMs = 0L
        troubleInARow = 0
        _meta.update { it.copy(isPlaying = false, isBuffering = false, error = "Songs kept stopping, so playback paused. Check your connection, then press play.") }
        _progress.update { it.copy(positionMs = 0L) }
    }

    /** Lines up the next song in the queue (audio and all) so it follows with no gap. */
    private fun prepareNext() {
        val want = if (_meta.value.repeatMode == RepeatMode.ONE) null else _meta.value.queue.firstOrNull()
        // (By recording too: a room's host says which one it found.)
        if (want?.playId == preparedFor && (want?.videoId == null || preparedVideo == null || want.videoId == preparedVideo)) return
        dropPrepared()
        if (want == null) return
        val request = ++prepareRequest
        preparedFor = want.playId; preparedVideo = want.videoId
        scope.launch {
            val loaded = runCatching { openDeck(want) { 0L } }.getOrNull()
            if (loaded == null || request != prepareRequest || preparedFor != want.playId) { loaded?.deck?.close(); return@launch }
            preparedQuality = loaded.quality; preparedVideo = loaded.resolved?.videoId
            engine.setNext(loaded.deck)
            Log.d(TAG, "prepared ahead song='${want.title}'")
        }
    }

    private fun dropPrepared() {
        prepareRequest++
        preparedFor = null
        preparedQuality = null
        engine.setNext(null)
    }

    // ---- what the engine reports

    private val engineListener = object : EngineListener {
        override fun onTransition(from: Deck, to: Deck) { scope.launch { transitioned(from, to) } }
        override fun onEnded(deck: Deck) { scope.launch { ended(deck) } }
        override fun onError(deck: Deck, error: Throwable) { scope.launch { recover(deck, error) } }
        override fun onBuffering(buffering: Boolean) { _meta.update { it.copy(isBuffering = buffering) } }
    }

    /**
     * A song's audio ran out. If that's well before its end, the stream broke off (YouTube cut it, or
     * gave back nothing) — fetch it again from there rather than skipping on, which used to run
     * through song after song. Twice at most per song; then it counts as a song that won't play.
     */
    private suspend fun ended(deck: Deck) {
        val song = songOf(deck) ?: return
        if (song.playId != _meta.value.currentSong?.playId) return
        if (deck.endedEarly) {
            val tries = earlyEnds.merge(song.playId, 1, Int::plus) ?: 1
            if (tries <= 2) recover(deck, IOException("audio ended early at ${deck.decodedPositionMs}ms of ${deck.durationMs}ms"))
            else failed(song, IOException("audio keeps ending early"))
            return
        }
        advance(userInitiated = false)
    }
    private val earlyEnds = HashMap<String, Int>()

    /** The lined-up song took over (it was in the queue's first slot). */
    private fun transitioned(from: Deck, to: Deck) {
        val newSong = songOf(to) ?: return
        val previous = songOf(from)
        // Moved on by itself within seconds of starting: something's wrong with the songs or the connection.
        val byUser = userSkip.also { userSkip = false }
        if (!byUser && from.decodedPositionMs - from.startMs < QUICK_MS && ++troubleInARow >= 3) { halt("songs kept ending within seconds"); return }
        if (previous != null && previous.playId != newSong.playId) backStack.addLast(previous)
        playRequest++
        val queue = _meta.value.queue
        val at = queue.indexOfFirst { it.playId == newSong.playId }
        val rest = if (at >= 0) queue.drop(at + 1) else queue
        val remaining = if (previous != null && previous.playId != newSong.playId) round.left(previous, rest, _meta.value.repeatMode == RepeatMode.ALL) else rest
        _meta.update { it.copy(currentSong = newSong, queue = remaining, isBuffering = false, isPlaying = true, error = null, streamQuality = preparedQuality) }
        _progress.value = PlaybackProgress(0L, to.durationMs)
        preparedFor = null
        preparedQuality = null
        recordStart(newSong)
        queueTouched = false
        if (remaining.isEmpty() && _meta.value.repeatMode == RepeatMode.OFF) fillWithRadio(newSong, newSong.videoId ?: Downloads.downloadedSong(newSong.playId)?.videoId, continuing = true)
        prepareNext()
        persistSoon()
        Log.d(TAG, "gapless advance to '${newSong.title}'")
    }

    /**
     * The playing song's audio stopped coming: a dropped connection, a network change, or a URL
     * that expired. Fetch it again and carry on from the same spot; only a song that's actually
     * broken gets skipped.
     */
    private suspend fun recover(deck: Deck, error: Throwable) {
        val song = songOf(deck) ?: return
        if (song.playId != _meta.value.currentSong?.playId) return
        val position = deck.decodedPositionMs
        Log.w(TAG, "playback of '${song.title}' stopped at ${position}ms: ${error.javaClass.simpleName}: ${error.message}")
        if (!isNetworkError(error)) { failed(song, error); return }
        if (error is StreamExpiredException) YouTubeExtractorService.invalidateAllStreams()
        val request = ++playRequest
        dropPrepared()
        recovering = true
        _progress.update { it.copy(positionMs = position) }
        _meta.update { it.copy(isBuffering = true) }
        val loaded = load(song, position, request)
        if (request != playRequest) { loaded?.deck?.close(); return }
        recovering = false
        if (loaded == null) return
        engine.play(loaded.deck)
        _meta.update { it.copy(error = null, streamQuality = loaded.quality, isPlaying = true, isBuffering = false) }
        prepareNext()
    }

    /** Fetching the playing song again after its audio stopped coming. */
    private var recovering = false

    // ---- transport

    actual fun playFromList(songs: List<Song>, startIndex: Int) {
        // (Resets the trouble count through playSong: you picked something.)
        if (songs.isEmpty()) return
        val start = startIndex.coerceIn(songs.indices)
        val rest = songs.subList(start + 1, songs.size)
        playSong(songs[start], rest, autoFillQueue = rest.isEmpty())
    }

    actual fun togglePlayPause() { scope.launch { toggle() } }

    private suspend fun toggle() {
        if (!wantsToPlay && Followed.comeBack != null && withContext(Dispatchers.Main) { Followed.comeBack?.invoke() } == true) return
        when {
            (engine.current == null || recovering) && _meta.value.isPlaying -> {
                // Still loading (or about to move on from a song that wouldn't play): pause stops that,
                // instead of starting the song loading all over again.
                playRequest++
                loading = false; recovering = false
                engine.stop()
                dropPrepared()
                pendingStartMs = _progress.value.positionMs
                _meta.update { it.copy(isPlaying = false, isBuffering = false) }
                persistNow()
            }
            engine.current == null -> {
                // Restored from last time (or stopped): load it and start from where it was.
                troubleInARow = 0
                val song = _meta.value.currentSong ?: return
                val at = pendingStartMs ?: _progress.value.positionMs
                startSong(song, _meta.value.queue, autoFillQueue = _meta.value.queue.isEmpty(), startMs = at, recordPlay = false)
            }
            engine.playing -> { engine.pause(); _meta.update { it.copy(isPlaying = false) }; persistNow() }
            else -> { engine.resume(); _meta.update { it.copy(isPlaying = true) } }
        }
    }

    actual fun togglePlayPauseIfPlaying() {
        scope.launch { if (_meta.value.isPlaying) toggle() }
    }

    actual fun seekTo(ms: Long) {
        scope.launch {
            _progress.update { it.copy(positionMs = ms) }
            val playing = engine.current ?: run { pendingStartMs = ms; persistNow(); return@launch }
            val song = songOf(playing) ?: return@launch
            // Same file, new starting point: the cues take it straight to the right place.
            val deck = newDeck(song, playing.source, playing.header, ms.coerceIn(0, (playing.durationMs - 500).coerceAtLeast(0)))
            engine.replaceCurrent(deck)
            persistSoon()
        }
    }

    actual fun heardAtMs(): Long? = if (engine.current != null) engine.positionMs else null

    actual fun alignBy(ms: Long): Long? = if (engine.shift(ms)) kotlin.math.abs(ms).coerceAtMost(5_000) + 250 else null

    actual fun next() { scope.launch { noteEarlySkip(); moveOn() } }

    actual fun cue(entry: Entry) {
        scope.launch {
            if (hold(entry)) return@launch
            val deck = engine.current
            val song = _meta.value.currentSong ?: return@launch
            if (deck == null || songOf(deck)?.playId != song.playId) {
                // Restored from last time, and not loaded yet.
                troubleInARow = 0
                startSong(song, _meta.value.queue, autoFillQueue = false, startMs = pendingStartMs ?: _progress.value.positionMs, recordPlay = false, entry = entry)
            } else comeIn(deck, song, entry)
        }
    }

    private fun comeIn(deck: Deck, song: Song, entry: Entry) {
        val plays = entry.plays()
        val early = entry.startsIn(deck.decodedPositionMs)
        val inHand = deck.bufferedSamples * 1000L / (SAMPLE_RATE * CHANNELS)
        // (Within what's decoded: no loading, not even from the disk.)
        if (!plays || early > 1_000 || -early > (inHand - 1_000).coerceAtLeast(0)) {
            engine.replaceCurrent(newDeck(song, deck.source, deck.header, entry.atMs(0).coerceIn(0, (deck.durationMs - 500).coerceAtLeast(0))))
        }
        if (plays) engine.cue(entry.startsIn) else engine.pause()
        _meta.update { it.copy(isPlaying = plays) }
        persistSoon()
    }

    actual fun moveOn(entry: Entry?) {
        scope.launch {
            troubleInARow = 0
            val want = _meta.value.queue.firstOrNull()
            userSkip = true
            if (want != null && preparedFor == want.playId && engine.skipToNext()) { // already loaded: instant
                if (entry != null) cue(entry) // (once the change of song has been noted)
                return@launch
            }
            userSkip = false
            advance(userInitiated = true, entry)
        }
    }

    private suspend fun advance(userInitiated: Boolean, entry: Entry? = null, wasPlayed: Boolean = true) {
        val s = _meta.value
        when {
            // (A song that wouldn't play isn't tried round and round.)
            s.repeatMode == RepeatMode.ONE && !userInitiated && wasPlayed && s.currentSong != null ->
                startSong(s.currentSong, s.queue, autoFillQueue = false, startMs = 0L)
            s.queue.isNotEmpty() -> {
                val remaining = s.queue.drop(1)
                startSong(s.queue.first(), remaining, autoFillQueue = remaining.isEmpty(), startMs = 0L, entry = entry, wasPlayed = wasPlayed)
            }
            s.repeatMode == RepeatMode.ALL && s.currentSong != null -> startSong(s.currentSong, emptyList(), autoFillQueue = true, startMs = 0L)
            else -> {
                engine.stop()
                pendingStartMs = 0L
                _meta.update { it.copy(isPlaying = false, isBuffering = false) }
                _progress.update { it.copy(positionMs = 0L) }
            }
        }
    }

    actual fun previous() {
        scope.launch {
            if (engine.current != null && engine.positionMs > 3_000) { seekTo(0); return@launch }
            val prev = backStack.removeLastOrNull() ?: run { seekTo(0); return@launch }
            troubleInARow = 0
            val current = _meta.value.currentSong
            val requeue = if (current != null) listOf(current) + _meta.value.queue else _meta.value.queue
            startSong(prev, requeue, autoFillQueue = false, startMs = 0L)
            backStack.removeLastOrNull() // startSong put the song we left back on the stack; going back shouldn't grow it
        }
    }

    actual fun toggleShuffle() = edit { it.copy(shuffle = !it.shuffle, queue = if (!it.shuffle) it.queue.shuffled() else it.queue) }

    actual fun cycleRepeat() = setRepeat(when (_meta.value.repeatMode) { RepeatMode.OFF -> RepeatMode.ALL; RepeatMode.ALL -> RepeatMode.ONE; RepeatMode.ONE -> RepeatMode.OFF })

    actual fun setRepeat(mode: RepeatMode) {
        if (_meta.value.repeatMode == mode) return
        scope.launch {
            _meta.update { m ->
                val all = mode == RepeatMode.ALL
                m.copy(repeatMode = mode, queue = if ((m.repeatMode == RepeatMode.ALL) != all) round.turned(all, m.currentSong, m.queue) else m.queue)
            }
            prepareNext()
            persistSoon()
        }
    }

    actual fun moveQueueItem(from: Int, to: Int) = edit { m ->
        if (from !in m.queue.indices || to !in m.queue.indices || from == to) m
        else m.copy(queue = m.queue.toMutableList().apply { add(to, removeAt(from)) })
    }

    /** Each song is in the queue at most once (the Queue screen keys its list by song). */
    actual fun addToQueue(song: Song) = edit { m -> if (m.queue.any { it.playId == song.playId }) m else m.copy(queue = m.queue + song) }

    actual fun removeFromQueue(song: Song) = edit { m -> m.copy(queue = m.queue.filterNot { it.playId == song.playId }) }

    actual fun clearQueue() = edit { it.copy(queue = emptyList()) }

    actual fun setQueue(songs: List<Song>) = edit { m -> m.copy(queue = songs.distinctBy { it.playId }.filterNot { it.playId == m.currentSong?.playId }) }

    actual fun playQueueItemAt(index: Int) {
        scope.launch {
            val q = _meta.value.queue
            if (index !in q.indices) return@launch
            troubleInARow = 0
            val remaining = q.toMutableList().apply { removeAt(index) }
            startSong(q[index], remaining, autoFillQueue = remaining.isEmpty(), startMs = 0L)
        }
    }

    actual fun consumeError() { _meta.update { it.copy(error = null) } }

    /** A queue change: apply it, re-line-up the next song if that changed, and remember it. */
    private fun edit(change: (PlaybackMeta) -> PlaybackMeta) {
        scope.launch {
            _meta.update(change)
            queueTouched = true
            prepareNext()
            persistSoon()
        }
    }

    // ---- remembering

    private fun recordStart(song: Song) {
        SessionTaste.started(song)
        AppGraph.appScope.launch {
            AppGraph.prefs.pushHistory(song)
            TasteProfile.recordPlay(song)
            AppGraph.prefs.countPlay()
        }
    }

    /** A song you started hearing and skipped within seconds is a "not this" — a buffering song you gave up on isn't. */
    private fun noteEarlySkip() {
        val song = _meta.value.currentSong ?: return
        val position = engine.positionMs
        val duration = _progress.value.durationMs
        if (engine.current != null && position in EARLY_SKIP_MIN_MS until EARLY_SKIP_MAX_MS && (duration <= 0 || duration > 60_000)) {
            SessionTaste.skipped(song)
            AppGraph.appScope.launch { TasteProfile.recordSkip(song) }
        }
    }

    /** Twice a second: where the song is; every few seconds while playing, saved for next time. */
    private suspend fun tick() {
        var n = 0
        while (true) {
            delay(500)
            val deck = engine.current
            if (deck != null) {
                _progress.update { it.copy(positionMs = engine.positionMs, durationMs = engine.current?.durationMs ?: it.durationMs) }
                // A song that's really playing clears the count of songs that didn't.
                if (engine.playing && engine.positionMs - deck.startMs >= 10_000) troubleInARow = 0
                if (engine.playing && ++n % 10 == 0) persistNow()
            }
        }
    }

    private suspend fun restore() {
        val saved = AppGraph.prefs.playbackSnapshotJson.first() ?: return
        val snapshot = runCatching { json.decodeFromString(PlaybackSnapshot.serializer(), saved) }.getOrNull() ?: return
        val song = snapshot.currentSong ?: return
        if (_meta.value.currentSong != null) return
        _meta.update { it.copy(currentSong = song, queue = snapshot.queue, shuffle = snapshot.shuffle, repeatMode = snapshot.repeatMode, isPlaying = false) }
        _progress.value = PlaybackProgress(snapshot.positionMs, song.durationMs())
        pendingStartMs = snapshot.positionMs
    }

    private suspend fun persistNow() {
        val m = _meta.value
        val song = m.currentSong ?: run { AppGraph.prefs.clearPlaybackSnapshot(); return }
        val position = if (engine.current != null) engine.positionMs else pendingStartMs ?: _progress.value.positionMs
        val snapshot = PlaybackSnapshot(song, m.queue, position, m.shuffle, m.repeatMode)
        runCatching { json.encodeToString(PlaybackSnapshot.serializer(), snapshot) }.getOrNull()?.let { AppGraph.prefs.savePlaybackSnapshotJson(it) }
    }

    private fun persistSoon() { scope.launch { persistNow() } }

    private fun Song.durationMs(): Long = duration * 1000L

    /** A song that moves on by itself sooner than this didn't really play. */
    private const val QUICK_MS = 8_000L
}
