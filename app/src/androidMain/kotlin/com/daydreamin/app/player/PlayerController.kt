package com.daydreamin.app.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.daydreamin.app.DaydreaminApp
import com.daydreamin.app.data.download.Downloads
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.repository.toSong
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.youtube.ResolvedStream
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val TAG = "PlaybackTiming"

/** How many upcoming songs stay fully resolved and buffered inside the player's own playlist
 *  at all times — not just the very next one. One is enough for "let it play through and
 *  transition naturally", but real usage skips ahead multiple times in a row while browsing,
 *  and only the first of those skips was ever actually instant before; the rest still paid the
 *  full resolve-then-buffer cost. Two covers a quick double-skip without over-fetching. */
private const val PREPARE_AHEAD = 2

/** Skipping a song you've heard at least this much of, but less than [EARLY_SKIP_MAX_MS], counts against it in recommendations. */
private const val EARLY_SKIP_MIN_MS = 1_500L
private const val EARLY_SKIP_MAX_MS = 30_000L

/**
 * The single owner of playback state for the whole app. Screens read [meta] / [progress]
 * and call these functions instead of touching [MediaController] directly — it resolves a
 * playable stream URL on-device before handing anything to the player, prefetches the next
 * queue item's stream while the current song plays so skipping forward feels instant, and
 * manages the "Up Next" queue itself (the service only ever holds one media item at a time;
 * queue items are resolved on demand, or already warm from prefetch, as they're reached).
 */
actual object PlayerController {

    private val app get() = DaydreaminApp.instance
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var controller: MediaController? = null
    private val backStack = ArrayDeque<Song>()
    private var tickerJob: Job? = null
    private var connecting = false
    private var restored = false

    // The next [PREPARE_AHEAD] songs already resolved and appended to the player's own
    // internal playlist (right after the current item, in queue order), so ExoPlayer starts
    // buffering them in the background *while the current song is still playing* — that's
    // what makes transitions instant instead of a fresh resolve-then-buffer pause, including
    // for a second/third quick skip, not just the first one.
    private val preparedAheadPlayIds = mutableListOf<String>()
    private val preparedResolved = mutableMapOf<String, ResolvedStream>()
    // When each entry above was resolved — a prepared item can sit unused for a long time (a
    // long current song, a long pause), and the googlevideo URL baked into its MediaItem at
    // prepare time expires the same as any other resolve, regardless of how "ready" it looks.
    // Without this we'd only discover that at the exact moment it's finally needed — see
    // refreshNearExpiryPreparedItems, which uses this to catch it before then.
    private val preparedAtMs = mutableMapOf<String, Long>()
    private var prepareUpcomingRequestId = 0

    // How many full playlist swaps (playSong / restore) are between "we've decided to replace the
    // player's playlist" and "setMediaItem actually did". Their resolve step can take seconds,
    // and until it lands the *old* playlist is still live but about to be wiped: a queue change
    // in that window used to make prepareUpcoming() append songs to the doomed playlist and
    // record them as prepared — then the swap wiped them, leaving bookkeeping that claimed two
    // prepared songs the player didn't have, and the next skip silently lost its gapless
    // transition (measured: first audio 1.8s after Next instead of instant). While this is
    // non-zero prepareUpcoming() stands down; each swap's own tail call to it reconciles against
    // the then-latest queue, so nothing is lost by waiting.
    private var pendingPlaylistSwaps = 0

    // Some individual YouTube videos genuinely have no usable audio stream (no adaptive audio
    // rendition, taken down, region-locked) — that's a property of that one video, not a reason
    // to kill the whole listening session. This tracks a run of back-to-back failures so a
    // real outage (every song failing) still surfaces a clear error instead of silently
    // cascading through the entire queue.
    /** The song most recently re-resolved in place after its stream URL failed (see
     *  [recoverCurrentSong]); cleared once it's audibly playing again. Guards against looping. */
    private var recoveredPlayId: String? = null

    /**
     * Which play request owns the player. Every playSong / recovery / restore / skip takes the
     * next number, and a stream lookup that finishes after a newer request has started is dropped
     * instead of being handed to the player. Without this, two lookups in flight (a skip after an
     * error, then you tapping a song) raced: whichever finished *last* took the player, so the
     * screen could show the song you tapped while a different one played.
     */
    private var playRequest = 0

    /** Network-error recoveries for the current song since it last played; capped so a stream that's broken for good still gets skipped. */
    private var networkRecoveries = 0
    private var consecutiveResolveFailures = 0
    private const val MAX_CONSECUTIVE_RESOLVE_FAILURES = 3
    private const val MAX_NETWORK_RECOVERIES = 4
    private const val NETWORK_WAIT_MS = 45_000L
    private const val NETWORK_ATTEMPTS = 3
    // The last song that actually, successfully started playing — what [handlePlaybackFailure]
    // reverts the displayed "current song" to when a resolve failure gives up with nothing left
    // to fall back on, since the player itself never actually left this song.
    private var lastKnownGoodSong: Song? = null

    // Startup-latency instrumentation: which mediaId we most recently asked the player to
    // start, and when, so the listener callbacks below can log how long buffering/first-audio
    // actually took — without this we'd be guessing at startup performance instead of measuring it.
    private var pendingStartMediaId: String? = null
    private var pendingStartRequestedAtMs: Long = 0L
    private var pendingStartIsRestore = false

    private val _meta = MutableStateFlow(PlaybackMeta())
    actual val meta: StateFlow<PlaybackMeta> = _meta

    private val _progress = MutableStateFlow(PlaybackProgress())
    actual val progress: StateFlow<PlaybackProgress> = _progress

    /** Safe to call from anywhere, any number of times — the Service calls this itself on
     *  creation (so playback ownership, including restoration, never depends on any UI ever
     *  having opened), and the UI calls it too when it does open; whichever runs first wins. */
    actual val wantsToPlay: Boolean get() = comingIn || controller?.playWhenReady == true || (pendingStartMediaId != null && !pendingStartIsRestore && !startPaused)

    actual fun ensureConnected() = ensureConnected(com.daydreamin.app.DaydreaminApp.instance)

    /** Connected to the playback service (a widget's press from a closed app waits for this). */
    val isConnected: Boolean get() = controller != null

    actual suspend fun awaitReady() {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { ensureConnected() }
        kotlinx.coroutines.withTimeoutOrNull(10_000) { while (!isConnected) kotlinx.coroutines.delay(50) }
    }

    /** Warms the first seconds of [song] so tapping it starts at once (Home's top pick). */
    actual suspend fun warmUp(song: Song) = SongPrecacher.precacheLeadIn(com.daydreamin.app.DaydreaminApp.instance, song)

    fun ensureConnected(context: Context) {
        if (controller != null || connecting) return
        connecting = true
        val token = SessionToken(context.applicationContext, ComponentName(context.applicationContext, PlaybackService::class.java))
        val future = MediaController.Builder(context.applicationContext, token).buildAsync()
        future.addListener({
            controller = future.get()
            attachListener()
            applyRepeat()
            startTicker()
            connecting = false
            NetworkWatch.watchForChanges(app, "player") { onNetworkChanged() }
            restoreIfNeeded()
        }, MoreExecutors.directExecutor())
    }

    /**
     * The app was swiped out of Recents and the service has paused and asked to stop. A connected
     * controller keeps the service (and its notification) alive, so let go of it; the next launch
     * reconnects, and Play picks the song back up where it was (see [togglePlayPause]).
     */
    actual fun disconnect() {
        val c = controller ?: return
        c.currentPosition.takeIf { c.currentMediaItem?.mediaId == _meta.value.currentSong?.playId }?.let { pos ->
            _progress.update { it.copy(positionMs = pos.coerceAtLeast(0)) }
        }
        _meta.update { it.copy(isPlaying = false, isBuffering = false) }
        persistSnapshotSoon()
        tickerJob?.cancel()
        preparedAheadPlayIds.clear()
        controller = null
        c.release()
    }

    private fun attachListener() {
        controller?.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!comingIn) _meta.update { it.copy(isPlaying = isPlaying) }
                // The song is audibly playing again — its next URL failure gets a fresh in-place attempt.
                if (isPlaying && controller?.currentMediaItem?.mediaId == recoveredPlayId) recoveredPlayId = null
                if (isPlaying) networkRecoveries = 0
                // A pause (user, audio-focus loss, headphones out) is exactly when the process
                // is most likely to be killed next, and the ticker only saves while playing —
                // so save the exact pause position instead of one up to ~5s stale.
                if (!isPlaying) {
                    val c = controller
                    // Only trust the player's position if it's still on the song we think is current
                    // (mid-swap it can briefly report the previous song's position).
                    if (c != null && c.currentMediaItem?.mediaId == _meta.value.currentSong?.playId) {
                        _progress.update { it.copy(positionMs = c.currentPosition.coerceAtLeast(0)) }
                    }
                    persistSnapshotSoon()
                }
                if (isPlaying && pendingStartMediaId != null && controller?.currentMediaItem?.mediaId == pendingStartMediaId) {
                    Log.d(TAG, "first audio at +${SystemClock.elapsedRealtime() - pendingStartRequestedAtMs}ms")
                    pendingStartMediaId = null
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!comingIn) _meta.update { it.copy(isBuffering = playbackState == Player.STATE_BUFFERING) }
                _progress.update { it.copy(durationMs = controller?.duration?.coerceAtLeast(0) ?: 0L) }
                if (playbackState == Player.STATE_READY && pendingStartMediaId != null && controller?.currentMediaItem?.mediaId == pendingStartMediaId) {
                    Log.d(TAG, "buffered/ready at +${SystemClock.elapsedRealtime() - pendingStartRequestedAtMs}ms")
                    // A restore deliberately never calls play(), so there's no later "first
                    // audio" event to log — this is the last timing signal we'll get for it.
                    if (pendingStartIsRestore) pendingStartMediaId = null
                }
                if (playbackState == Player.STATE_ENDED) {
                    scope.launch { advance(userInitiated = false) }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // AUTO = the player itself moved on to the pre-buffered next item (song ended
                // naturally); SEEK = we called seekToNextMediaItem() for an instant manual skip.
                // Either way the transition already happened gaplessly — this just syncs our
                // state to match. A transition from our own setMediaItem() swap (e.g. tapping an
                // unrelated song) reports PLAYLIST_CHANGED instead, which playSong() already
                // handles itself, so it's ignored here.
                // (A crossfade's hand-over to the other player can be reported as a repeat too: only the same song again is one.)
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT && mediaItem?.mediaId == _meta.value.currentSong?.playId) {
                    // Repeat one: the same song from the top. It counts as played again.
                    _meta.value.currentSong?.let(::recordStart)
                    _progress.update { it.copy(positionMs = 0L) }
                } else if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                    onGaplessAdvance(mediaItem)
                } else if (
                    // A crossfade hands the session to the second player mid-fade (see Crossfader), which
                    // reaches us as a playlist change onto the next song in the queue. Our own swaps
                    // (playSong, recovery, restore) always land on the song already marked current.
                    pendingPlaylistSwaps == 0 &&
                    mediaItem != null &&
                    mediaItem.mediaId != _meta.value.currentSong?.playId &&
                    _meta.value.queue.any { it.playId == mediaItem.mediaId }
                ) {
                    onGaplessAdvance(mediaItem)
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // Distinct from a resolve-time failure (caught before the player is ever
                // touched): this is the stream URL itself failing once ExoPlayer actually tries
                // to fetch audio from it — expired googlevideo URL, a mid-buffer network drop,
                // a server-side error. The player really did stop this time, so (unlike a
                // resolve failure) there's no "still actually playing" song to just redisplay.
                val song = _meta.value.currentSong ?: return
                Log.e(TAG, "player error on song='${song.title}': ${error.errorCodeName} ${error.message}", error)
                val position = controller?.currentPosition?.coerceAtLeast(0) ?: 0L
                val playWhenReady = controller?.playWhenReady ?: true
                when {
                    // The connection dropped or changed (mobile data <-> Wi-Fi changes the address the
                    // stream URL was signed for): stay on this song, wait for the network and resume
                    // it where it stopped. Skipping here jumped to another song on every network blip.
                    isNetworkStreamError(error.errorCode) && networkRecoveries < MAX_NETWORK_RECOVERIES -> {
                        networkRecoveries++
                        recoverCurrentSong(song, position, playWhenReady)
                    }
                    shouldRecoverInPlace(error.errorCode, song.playId, recoveredPlayId) -> recoverCurrentSong(song, position, playWhenReady)
                    else -> handlePlaybackFailure(song, error.message ?: error.errorCodeName, revertOnGiveUp = false)
                }
            }
        })
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            var tick = 0
            var astray: String? = null
            while (isActive) {
                tick++
                val c = controller
                // Whatever went wrong, the screen never stays on another song than the one that's heard.
                val heard = c?.currentMediaItem?.takeIf { pendingPlaylistSwaps == 0 && it.mediaId != _meta.value.currentSong?.playId && _meta.value.queue.any { q -> q.playId == it.mediaId } }
                if (heard != null && astray == heard.mediaId) { Log.w(TAG, "the player is on '${heard.mediaId}' and the screen wasn't"); astray = null; onGaplessAdvance(heard) } else astray = heard?.mediaId
                if (c != null && c.isPlaying) {
                    _progress.update { it.copy(positionMs = c.currentPosition.coerceAtLeast(0), durationMs = c.duration.coerceAtLeast(0)) }
                    // Position changes constantly but doesn't need disk-write-per-tick durability
                    // — every ~5s is enough to survive a crash without losing more than a few
                    // seconds of "where you were", at a fraction of the I/O.
                    if (tick % 10 == 0) persistSnapshotNow()
                }
                // Deliberately outside the isPlaying check — a long pause is exactly the case
                // where a prepared-ahead item's URL can go stale before it's ever used.
                if (tick % 120 == 0) refreshNearExpiryPreparedItems()
                delay(500)
            }
        }
    }

    /** Prepared-ahead items can sit unused for a long time — a long current song, or the user
     *  just leaves it paused — long enough for the googlevideo URL already baked into their
     *  MediaItem to expire before they're ever actually needed, discovered only as a hard
     *  player error at the exact moment of transition. Checked every ~60s regardless of play
     *  state and refreshes anything within [YouTubeExtractorService.STREAM_CACHE_TTL_MS] of
     *  expiring, in place, via [Player.replaceMediaItem] — the queue position and everything
     *  else about the player's state is untouched; only that one not-yet-reached item's
     *  underlying URL changes underneath it. */
    private fun refreshNearExpiryPreparedItems() {
        if (preparedAheadPlayIds.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val refreshMarginMs = 3 * 60 * 1000L
        preparedAheadPlayIds.toList().forEachIndexed { index, playId ->
            val preparedAt = preparedAtMs[playId] ?: return@forEachIndexed
            if (now - preparedAt < YouTubeExtractorService.STREAM_CACHE_TTL_MS - refreshMarginMs) return@forEachIndexed
            val song = _meta.value.queue.getOrNull(index)?.takeIf { it.playId == playId } ?: return@forEachIndexed
            scope.launch {
                val fresh = resolveStreamWithRetry(song).getOrNull() ?: return@launch
                val cur = controller ?: return@launch
                // Re-verify this song is still prepared at a real position — the queue may have
                // changed (reorder, skip, radio mix landing) while this resolve was in flight.
                val liveIndex = preparedAheadPlayIds.indexOf(playId)
                if (liveIndex == -1) return@launch
                val playerIndex = cur.currentMediaItemIndex + 1 + liveIndex
                if (playerIndex >= cur.mediaItemCount) return@launch
                cur.replaceMediaItem(playerIndex, buildMediaItem(song, fresh))
                preparedResolved[playId] = fresh
                preparedAtMs[playId] = SystemClock.elapsedRealtime()
                Log.d(TAG, "refreshed near-expiry prepared item '${song.title}' before it was ever needed")
            }
        }
    }

    /** Restores the last-known playback state (song, queue, position, shuffle, repeat) from
     *  disk — runs at most once per process lifetime, the first time a [MediaController]
     *  successfully connects, regardless of whether that connection was initiated by
     *  [PlaybackService] itself or later by the UI. Lands paused (never auto-plays) so a cold
     *  restore never surprises the user with audio; they choose when to resume. */
    private fun restoreIfNeeded() {
        if (restored) return
        restored = true
        scope.launch {
            val json = app.prefs.playbackSnapshotJson.first() ?: return@launch
            val snapshot = runCatching { Json.decodeFromString<PlaybackSnapshot>(json) }.getOrNull() ?: return@launch
            val song = snapshot.currentSong ?: return@launch
            if (_meta.value.currentSong != null) return@launch // something already started playing before this landed — don't clobber it

            Log.d(TAG, "restoring song='${song.title}' positionMs=${snapshot.positionMs} queueSize=${snapshot.queue.size}")
            val request = ++playRequest
            pendingStartMediaId = song.playId
            pendingStartRequestedAtMs = SystemClock.elapsedRealtime()
            pendingStartIsRestore = true

            _meta.update {
                it.copy(
                    currentSong = song,
                    queue = snapshot.queue,
                    shuffle = snapshot.shuffle,
                    repeatMode = snapshot.repeatMode,
                    isBuffering = true,
                )
            }
            applyRepeat()
            _progress.update { PlaybackProgress(positionMs = snapshot.positionMs, durationMs = 0L) }

            // Same window as playSong(): the resolve below can take seconds, during which a
            // queue change must not make prepareUpcoming() build on a playlist we're about to replace.
            pendingPlaylistSwaps++
            var swapReleased = false
            fun releaseSwap() { if (!swapReleased) { swapReleased = true; pendingPlaylistSwaps-- } }
            try {
                Downloads.awaitReady()
                if (request != playRequest) return@launch
                downloadedItem(song)?.let { item ->
                    // Downloaded: restores with no connection and no lookup.
                    controller?.setMediaItem(item, snapshot.positionMs)
                    releaseSwap()
                    controller?.prepare()
                    if (playWhenRestored) controller?.play()
                    lastKnownGoodSong = song
                    _meta.update { it.copy(isBuffering = false, streamQuality = "Downloaded") }
                    prepareUpcoming()
                    return@launch
                }
                val result = resolveStreamWithRetry(song)
                if (request != playRequest) return@launch // you started something else meanwhile
                val resolved = result.getOrNull()
                if (resolved == null) {
                    Log.w(TAG, "restore failed song='${song.title}' error=${result.exceptionOrNull()?.message}")
                    _meta.update { it.copy(isBuffering = false, error = "Couldn't restore \"${song.title}\": ${result.exceptionOrNull()?.message ?: "unknown error"}") }
                    pendingStartMediaId = null
                    return@launch
                }
                // setMediaItem(item, startPositionMs) sets both atomically — a separate seekTo()
                // call right after prepare() raced the session's command-availability sync in
                // testing and silently landed at position 0 instead of the restored position.
                controller?.setMediaItem(buildMediaItem(song, resolved), snapshot.positionMs)
                releaseSwap()
                controller?.prepare()
                if (playWhenRestored) controller?.play()
                lastKnownGoodSong = song
                val qualityLabel = "${resolved.codec.uppercase().removePrefix("WEBMA_").removePrefix("M4A_")} · ${resolved.bitrateKbps} kbps"
                _meta.update { it.copy(isBuffering = false, streamQuality = qualityLabel) }
                prepareUpcoming()
            } finally {
                releaseSwap()
                playWhenRestored = false
            }
        }
    }
    /** Play was pressed while the last song was still being restored. */
    private var playWhenRestored = false

    /** Play from outside the app (a car, a Bluetooth button) with nothing loaded yet. */
    fun playOnceRestored() {
        if (pendingStartIsRestore) playWhenRestored = true
    }

    /** [app.repository.resolveStream] fails transiently often enough (a flaky network blip,
     *  YouTube briefly rate-limiting) that surfacing an error to the user on the very first
     *  failure is premature — one silent retry after a short backoff clears most of them
     *  without the user ever noticing. Deliberately *only* for transient failures: see
     *  [isTransientFailure]. */
    private suspend fun resolveStreamWithRetry(song: Song, maxRetries: Int = 1): Result<ResolvedStream> {
        var attempt = 0
        return retryTransient(maxRetries) {
            attempt++
            val startedAt = SystemClock.elapsedRealtime()
            val result = app.repository.resolveStream(song)
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            if (result.isSuccess) {
                Log.d(TAG, "resolve ok song='${song.title}' attempt=$attempt took=${elapsedMs}ms")
            } else {
                val error = result.exceptionOrNull()
                // Only transient failures (network, rate limit) get another attempt — a video
                // with no audio stream fails the same way twice, so retrying just delays the skip.
                Log.w(TAG, "resolve failed song='${song.title}' attempt=$attempt took=${elapsedMs}ms transient=${isTransientFailure(error)} error=${error?.message}")
            }
            result
        }
    }

    /** Writes the current song/queue/position/shuffle/repeat to disk so playback can resume
     *  after process death — cheap enough (small JSON blob) to call on every meaningful state
     *  change rather than only periodically. */
    private suspend fun persistSnapshotNow() {
        val m = _meta.value
        val song = m.currentSong
        if (song == null) {
            app.prefs.clearPlaybackSnapshot()
            return
        }
        val snapshot = PlaybackSnapshot(
            currentSong = song,
            queue = m.queue,
            positionMs = _progress.value.positionMs,
            shuffle = m.shuffle,
            repeatMode = m.repeatMode,
        )
        val json = runCatching { Json.encodeToString(snapshot) }.getOrNull() ?: return
        app.prefs.savePlaybackSnapshotJson(json)
    }

    /** Fire-and-forget version of [persistSnapshotNow] for call sites that aren't already
     *  inside a coroutine (most of the public queue/transport functions below). */
    private fun persistSnapshotSoon() {
        scope.launch { persistSnapshotNow() }
    }

    /** Play [song] now. If [queueContext] is empty, "Up Next" is auto-filled from YouTube's related tracks — resolved on-device, in the same call that finds the stream. */
    actual fun playSong(song: Song, queueContext: List<Song>, autoFillQueue: Boolean, entry: Entry?) {
        round.newList()
        startSong(song, queueContext, autoFillQueue, entry)
    }

    /** How the song that's loading comes in, when it plays in step with another device. */
    private var entry: Entry? = null
    /** Paused while the song was still loading: it comes in paused. */
    private var startPaused = false
    /** A song you picked is on its way, and the one before it is still what's in the player. */
    private val loadingAnother get() = pendingPlaylistSwaps > 0 && pendingStartMediaId != null && !pendingStartIsRestore
    private val round = GoingRound()
    private var gaveUp: String? = null
    actual val gaveUpOn: String? get() = gaveUp

    actual fun hold(entry: Entry): Boolean {
        if (pendingPlaylistSwaps == 0 || pendingStartIsRestore || pendingStartMediaId != _meta.value.currentSong?.playId) return false
        this.entry = entry
        return true
    }

    /** On its way in, in step with another device: silent, but as good as playing. */
    private var cueing: Job? = null
    private val comingIn get() = cueing?.isActive == true

    actual fun cue(entry: Entry) {
        if (hold(entry)) return
        val c = controller ?: return
        if (c.mediaItemCount == 0 || c.playbackState == Player.STATE_IDLE) { togglePlayPause(); return } // (nothing loaded: fetched, and put right after)
        if (entry.plays()) comeIn(c, entry, placed = false) else { cueing?.cancel(); c.pause(); seekTo(entry.atMs(0)) }
    }

    /**
     * Gets ready a little ahead of the other device, and starts when that one gets there. However long
     * the getting ready takes, the start is heard at the right moment. [placed]: it's getting ready already.
     */
    private fun comeIn(c: MediaController, entry: Entry, placed: Boolean) {
        cueing?.cancel(); aligning?.cancel()
        val id = _meta.value.currentSong?.playId
        cueing = scope.launch {
            _meta.update { it.copy(isPlaying = true, isBuffering = true) }
            c.pause()
            // From here on it's the player itself that's asked and told: by way of the controller each takes up to a tenth of a second, never the same.
            fun player(): Player = PlaybackService.audible ?: c
            suspend fun until(ms: Long, done: () -> Boolean) { val since = SystemClock.elapsedRealtime(); while (!done() && SystemClock.elapsedRealtime() - since < ms) delay(5) }
            until(1_000) { player().let { !it.playWhenReady && it.currentMediaItem?.mediaId == id } }
            if (placed) until(15_000) { c.playbackState != Player.STATE_BUFFERING }
            val p = player()
            var ready = placed
            for (attempt in 1..4) {
                if (!ready) {
                    val to = entry.atMs(if (attempt == 1) NEAR_AHEAD_MS else NEAR_AHEAD_MS + 150)
                    if (p.duration > 0 && to > p.duration - 500) break
                    p.seekTo(to); _progress.update { it.copy(positionMs = to) }
                }
                ready = false
                until(15_000) { p.playbackState != Player.STATE_BUFFERING }
                if (p.playbackState != Player.STATE_READY || p.currentMediaItem?.mediaId != id) break
                val early = entry.startsIn(p.currentPosition)
                if (early in 0..3_000) { delay(early); break }
                // (Too late for here: once more, a little further on, where it's loaded already.)
            }
            if (p.currentMediaItem?.mediaId == id) p.play()
            c.play() // (which makes the controller know it at once)
        }
        cueing?.invokeOnCompletion { scope.launch { controller?.let { p -> if (!comingIn) _meta.update { it.copy(isPlaying = p.isPlaying, isBuffering = p.playbackState == Player.STATE_BUFFERING || loadingAnother) } } } }
    }

    /** [song]'s audio is found: it starts, from the top and at once, or as its [entry] says. */
    private fun begin(item: MediaItem) {
        val how = entry.also { entry = null }
        // (Getting a song ready far into it takes about this long. If it's sooner, it waits.)
        val at = how?.atMs?.invoke(FAR_AHEAD_MS) ?: 0L
        val plays = how?.plays?.invoke() != false && !startPaused
        val c = controller ?: return
        cueing?.cancel()
        c.setMediaItem(item, at)
        if (at > 0) _progress.update { it.copy(positionMs = at) }
        c.prepare()
        when {
            !plays -> { pendingStartMediaId = null; startPaused = false; c.pause() }
            how != null -> comeIn(c, how, placed = true)
            else -> c.play()
        }
    }

    /** How far ahead of the other device to get ready: at a place that has to be fetched, and at one that's (nearly) loaded. */
    private const val FAR_AHEAD_MS = 900L
    private const val NEAR_AHEAD_MS = 250L

    private fun startSong(song: Song, queueContext: List<Song>, autoFillQueue: Boolean, entry: Entry? = null, wasPlayed: Boolean = true) {
        cueing?.cancel()
        this.entry = entry
        startPaused = false
        if (gaveUp == song.playId) gaveUp = null
        val previous = _meta.value.currentSong
        if (previous != null && previous.playId != song.playId) backStack.addLast(previous)
        // Same one-entry-per-song invariant as addToQueue — a playlist containing the same song
        // twice would otherwise put a duplicate straight into the queue.
        val queueContext = queueContext.distinctBy { it.playId }.filterNot { it.playId == song.playId }
            .let { q -> if (wasPlayed && previous != null && previous.playId != song.playId) round.left(previous, q, _meta.value.repeatMode == RepeatMode.ALL) else q }

        // We're establishing a brand new "current" song via a full swap below — any items we'd
        // previously pre-buffered as "next" no longer apply.
        preparedAheadPlayIds.clear()
        prepareUpcomingRequestId++ // kill any in-flight prepare loop still aimed at the playlist about to be replaced
        pendingPlaylistSwaps++
        pendingStartMediaId = song.playId
        pendingStartRequestedAtMs = SystemClock.elapsedRealtime()
        pendingStartIsRestore = false
        Log.d(TAG, "playSong requested song='${song.title}'")
        val request = ++playRequest

        // The song you're leaving stops now, not when the new one has finished loading: hearing the
        // old song carry on for seconds after picking another read as the app ignoring you.
        controller?.takeIf { it.playWhenReady && it.currentMediaItem?.mediaId != song.playId }?.pause()

        _meta.update { it.copy(currentSong = song, isBuffering = true, queue = queueContext, error = null) }
        _progress.update { PlaybackProgress(positionMs = 0L, durationMs = 0L) }
        recordStart(song)
        persistSnapshotSoon()

        scope.launch {
            var swapReleased = false
            fun releaseSwap() { if (!swapReleased) { swapReleased = true; pendingPlaylistSwaps-- } }
            try {
            Downloads.awaitReady()
            if (request != playRequest) return@launch
            val downloaded = downloadedItem(song)
            if (downloaded != null) {
                consecutiveResolveFailures = 0
                lastKnownGoodSong = song
                begin(downloaded)
                releaseSwap()
                Log.d(TAG, "playing downloaded '${song.title}'")
                _meta.update { it.copy(streamQuality = "Downloaded") }
                if (queueContext.isEmpty() && autoFillQueue) fillQueueAfterDownloaded(song)
                prepareUpcoming()
                persistSnapshotNow()
                return@launch
            }
            // Offline, and this song isn't on the phone: give a network switch a moment, then
            // carry on with the next downloaded song in the queue rather than failing on each one.
            if (!NetworkWatch.isOnline(app) && !NetworkWatch.awaitOnline(app, 5_000)) {
                if (request != playRequest) return@launch
                val next = queueContext.indexOfFirst { Downloads.isDownloaded(it.playId) }
                if (next >= 0) {
                    releaseSwap()
                    Log.w(TAG, "offline: '${song.title}' isn't downloaded — playing the next downloaded song")
                    _meta.update { it.copy(error = "Couldn't play \"${song.title}\": failed to connect") }
                    gaveUp = song.playId
                    startSong(queueContext[next], queueContext.drop(next + 1), autoFillQueue = false, wasPlayed = false)
                    return@launch
                }
            }
            val result = resolveWhenOnline(song, request) ?: return@launch // a newer request owns the player now
            val resolved = result.getOrNull()
            if (resolved == null) {
                releaseSwap()
                val error = result.exceptionOrNull()
                // No connection is not this song's fault — skipping would just fail the next one too.
                if (isTransientFailure(error)) giveUpOffline(song, error, revert = true)
                else handlePlaybackFailure(song, error?.message ?: "unknown error", revertOnGiveUp = true)
                return@launch
            }
            consecutiveResolveFailures = 0
            lastKnownGoodSong = song
            app.appScope.launch { TasteProfile.rememberVideoId(song, resolved.videoId) }
            begin(buildMediaItem(song, resolved))
            releaseSwap() // the old playlist is gone — prepareUpcoming() may work on the new one again
            Log.d(TAG, "prepare() called song='${song.title}' at +${SystemClock.elapsedRealtime() - pendingStartRequestedAtMs}ms")

            val qualityLabel = "${resolved.codec.uppercase().removePrefix("WEBMA_").removePrefix("M4A_")} · ${resolved.bitrateKbps} kbps"
            _meta.update { it.copy(streamQuality = qualityLabel) }

            val effectiveQueue = if (queueContext.isEmpty() && autoFillQueue) {
                val upNext = resolved.related.map { it.toSong() }.filterNot { it.playId == song.playId }
                _meta.update { it.copy(queue = upNext) }

                // Upgrade to YouTube Music's actual radio mix in the background — same
                // algorithm behind "Start Radio", much better than plain related videos.
                // Doesn't block playback, and only lands if we're still on this song.
                scope.launch { autoFillQueueFor(song, resolved) }

                upNext
            } else {
                queueContext
            }

            // Start buffering the next couple of songs *now*, inside the player's own queue,
            // while this one plays — this is what makes transitions gapless instead of a fresh
            // resolve-then-buffer pause, even across more than one quick skip.
            prepareUpcoming()
            persistSnapshotNow()
            } finally {
                releaseSwap() // covers cancellation or an unexpected throw — never leave prepareUpcoming() disabled
            }
        }
    }

    /**
     * The stream for [song] failed at the player level — a URL that expired, or one that stopped
     * working because the network changed under it (URLs are signed for the address that fetched
     * them). Rather than skipping a song you're listening to: wait for a connection, fetch a fresh
     * URL and put it back at [positionMs], keeping play/pause as it was. Follows the same
     * playlist-swap protocol as [playSong] since `setMediaItem` replaces the player's whole playlist
     * (including the pre-buffered next items, which [prepareUpcoming] restocks). Only a song that
     * fails for a reason other than the network gets skipped.
     */
    private fun recoverCurrentSong(song: Song, positionMs: Long, playWhenReady: Boolean) {
        val request = ++playRequest
        recoveredPlayId = song.playId
        Log.w(TAG, "stream failed for '${song.title}' — re-resolving and resuming at ${positionMs}ms (playWhenReady=$playWhenReady)")
        // A failing stream after a network change means every cached URL was signed for the old address.
        YouTubeExtractorService.invalidateAllStreams()
        preparedAheadPlayIds.clear()
        prepareUpcomingRequestId++
        pendingPlaylistSwaps++
        _meta.update { it.copy(isBuffering = true) }
        _progress.update { it.copy(positionMs = positionMs) }
        scope.launch {
            var swapReleased = false
            fun releaseSwap() { if (!swapReleased) { swapReleased = true; pendingPlaylistSwaps-- } }
            try {
                downloadedItem(song)?.let { item ->
                    // Downloaded: back in place from the phone, no network involved.
                    if (request != playRequest || _meta.value.currentSong?.playId != song.playId) return@launch
                    controller?.setMediaItem(item, positionMs)
                    releaseSwap()
                    controller?.prepare()
                    if (playWhenReady) controller?.play()
                    Log.d(TAG, "recovered '${song.title}' from its download at ${positionMs}ms")
                    prepareUpcoming()
                    return@launch
                }
                // Offline, and this song isn't on the phone: after a moment's grace for a network
                // switch, move on to the next downloaded song instead of waiting for a connection.
                if (!NetworkWatch.isOnline(app) && !NetworkWatch.awaitOnline(app, 5_000)) {
                    if (request != playRequest || _meta.value.currentSong?.playId != song.playId) return@launch
                    val queue = _meta.value.queue
                    val next = queue.indexOfFirst { Downloads.isDownloaded(it.playId) }
                    if (next >= 0) {
                        releaseSwap()
                        Log.w(TAG, "offline: '${song.title}' isn't downloaded — moving on to the next downloaded song")
                        _meta.update { it.copy(error = "Couldn't play \"${song.title}\": failed to connect") }
                        gaveUp = song.playId
                        startSong(queue[next], queue.drop(next + 1), autoFillQueue = false, wasPlayed = false)
                        return@launch
                    }
                }
                val result = resolveWhenOnline(song, request) ?: return@launch // you moved on while we waited
                if (_meta.value.currentSong?.playId != song.playId) return@launch
                val resolved = result.getOrNull()
                if (resolved == null) {
                    releaseSwap()
                    val error = result.exceptionOrNull()
                    if (isTransientFailure(error)) giveUpOffline(song, error, revert = false)
                    else handlePlaybackFailure(song, "couldn't refresh the stream", revertOnGiveUp = false)
                    return@launch
                }
                controller?.setMediaItem(buildMediaItem(song, resolved), positionMs)
                releaseSwap()
                controller?.prepare()
                if (playWhenReady) controller?.play()
                Log.d(TAG, "recovered '${song.title}' with a fresh stream at ${positionMs}ms")
                prepareUpcoming()
            } finally {
                releaseSwap()
            }
        }
    }

    /**
     * Resolves [song], riding out a network that's down or switching: waits for a connection
     * (up to [NETWORK_WAIT_MS]) and retries transient failures a few times. Returns null if a newer
     * play request took over meanwhile — the caller must then leave the player alone.
     */
    private suspend fun resolveWhenOnline(song: Song, request: Int): Result<ResolvedStream>? {
        var result: Result<ResolvedStream> = Result.failure(IOException("offline"))
        for (attempt in 1..NETWORK_ATTEMPTS) {
            if (!NetworkWatch.awaitOnline(app, NETWORK_WAIT_MS)) {
                result = Result.failure(IOException("failed to connect — offline"))
                break
            }
            if (request != playRequest) return null
            result = resolveStreamWithRetry(song)
            if (request != playRequest) return null
            if (result.isSuccess || !isTransientFailure(result.exceptionOrNull())) break
            if (attempt < NETWORK_ATTEMPTS) delay(1_500L * attempt)
        }
        return if (request == playRequest) result else null
    }

    /**
     * Couldn't reach YouTube even after waiting: stay on [song] (no skipping through the queue while
     * offline) and say so. Play tries again (see [togglePlayPause]). With [revert], a song that never
     * started gives the display back to the one still actually playing.
     */
    private fun giveUpOffline(song: Song, error: Throwable?, revert: Boolean) {
        pendingStartMediaId = null
        Log.w(TAG, "offline: song='${song.title}' — staying on it (${error?.message})")
        // The previous song is still what's loaded in the player (paused when you picked this one):
        // show that, so Play resumes what the screen says rather than a song under another's name.
        val previous = lastKnownGoodSong
        val stillLoaded = revert && previous != null && controller?.currentMediaItem?.mediaId == previous.playId
        _meta.update {
            it.copy(
                currentSong = if (stillLoaded) previous else it.currentSong,
                isBuffering = false,
                isPlaying = stillLoaded && controller?.isPlaying == true,
                error = "Couldn't play \"${song.title}\": failed to connect — you're offline",
            )
        }
    }

    /**
     * The phone moved to a different network. Stream URLs are signed for the old address, so
     * every cached one is dead, including the songs already lined up in the player for gapless
     * transitions — re-fetch those now on the new network instead of discovering it at the next
     * song. (The current song keeps playing from its buffer; if it needs more and its URL is
     * refused, [recoverCurrentSong] picks it up at the same position.)
     */
    private fun onNetworkChanged() {
        Log.d(TAG, "network changed — refreshing stream URLs signed for the old address")
        YouTubeExtractorService.invalidateAllStreams()
        Downloads.retryFailed()
        val c = controller ?: return
        if (pendingPlaylistSwaps > 0 || preparedAheadPlayIds.isEmpty()) return
        while (c.mediaItemCount > c.currentMediaItemIndex + 1) c.removeMediaItem(c.mediaItemCount - 1)
        preparedAheadPlayIds.clear()
        preparedResolved.clear()
        preparedAtMs.clear()
        prepareUpcomingRequestId++
        prepareUpcoming()
    }

    /** A song failing to play — whether it never resolved (no audio stream on that particular
     *  video, taken down, region-locked, already retried once in [resolveStreamWithRetry]) or
     *  it resolved fine but then errored out at the actual player level (an expired stream URL,
     *  a mid-buffer network drop) — used to just show an error and leave playback dead in the
     *  water. Now it behaves like every other music app: skip it and keep the session going, as
     *  long as there's something else queued and this isn't turning into a real outage (every
     *  song failing back to back).
     *
     *  [revertOnGiveUp] distinguishes the two cases when there's nothing left to skip to: a
     *  resolve failure never touched the player at all, so whatever played last is *still*
     *  genuinely playing — the display should revert to it rather than show a song that never
     *  loaded. A player-level error means the player really did stop; there's nothing to revert
     *  the display *to* (reverting would just recreate this same class of bug), so the failed
     *  song stays shown, honestly, alongside the error. */
    private fun handlePlaybackFailure(song: Song, reason: String, revertOnGiveUp: Boolean) {
        pendingStartMediaId = null
        consecutiveResolveFailures++
        val nextInQueue = _meta.value.queue.firstOrNull()
        if (nextInQueue != null && consecutiveResolveFailures <= MAX_CONSECUTIVE_RESOLVE_FAILURES) {
            Log.w(TAG, "unplayable song='${song.title}' ($reason) — skipping to next in queue")
            _meta.update { it.copy(error = "Skipped \"${song.title}\" — couldn't play it") }
            val remaining = _meta.value.queue.drop(1)
            gaveUp = song.playId
            startSong(nextInQueue, remaining, autoFillQueue = remaining.isEmpty(), wasPlayed = false)
        } else {
            Log.e(TAG, "giving up: song='${song.title}' ($reason), consecutiveFailures=$consecutiveResolveFailures, queueEmpty=${nextInQueue == null}")
            consecutiveResolveFailures = 0
            val previous = lastKnownGoodSong
            val revert = revertOnGiveUp && previous != null && controller?.currentMediaItem?.mediaId == previous.playId
            _meta.update {
                it.copy(
                    currentSong = if (revert) previous else it.currentSong,
                    isBuffering = false,
                    isPlaying = revert && controller?.isPlaying == true,
                    error = "Couldn't play \"${song.title}\": $reason",
                )
            }
        }
    }

    /** A downloaded song plays straight from the phone: no lookup and no connection needed. */
    private fun downloadedItem(song: Song): MediaItem? {
        val videoId = Downloads.downloadedSong(song.playId)?.videoId ?: return null
        return MediaItem.Builder()
            .setMediaId(song.playId)
            .setUri(Downloads.uriFor(videoId))
            .setCustomCacheKey(Downloads.cacheKeyFor(song.playId))
            .setMediaMetadata(metadataFor(song))
            .build()
    }

    private fun metadataFor(song: Song): MediaMetadata =
        MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setArtworkUri(song.artworkUrl.takeIf { it.isNotBlank() }?.let(Uri::parse))
            .build()

    private fun buildMediaItem(song: Song, resolved: ResolvedStream): MediaItem =
        MediaItem.Builder()
            .setMediaId(song.playId)
            .setUri(Uri.parse(resolved.streamUrl))
            // The disk cache (see AudioDiskCache / PlaybackService) needs a cache key that
            // stays stable across re-resolves — the stream URL itself is a signed, expiring
            // one-time link that's different every time, so keying by URL would never hit on a
            // later play of the same song. Folding in bitrate+codec, not just the video id,
            // means that if YouTube ever actually serves a different encoding for the same
            // video later, the key changes too and we safely re-fetch instead of risking
            // stitching mismatched cached bytes onto a differently-encoded stream.
            .setCustomCacheKey("v2_${resolved.videoId}_${resolved.bitrateKbps}_${resolved.codec}")
            .setMediaMetadata(metadataFor(song))
            .build()

    /**
     * Lands [song]'s YouTube Music radio as "Up Next", replacing the transient related-tracks
     * list. Everything queued grows out of this one song — the session is about what you just
     * chose to play. (This used to weave in radios of random liked songs by other artists, so a
     * few songs in, the queue drifted to your usual listening regardless of what you'd started.)
     *
     * A radio can be narrow — one artist's catalog, a collab's two artists — and the per-artist
     * cap then trims it short. In that case it's extended with the radios of a couple of its own
     * tracks by other artists: more variety, still seeded by this song. Runs in the background so
     * it never blocks playback starting.
     */
    private suspend fun autoFillQueueFor(song: Song, resolved: ResolvedStream) = autoFillQueueFor(song, resolved.videoId)

    /**
     * Up Next for a downloaded song: its radio when online (as for any song), and otherwise the rest
     * of your downloads, shuffled, so listening carries on with no connection.
     */
    private fun fillQueueAfterDownloaded(song: Song) {
        val videoId = Downloads.downloadedSong(song.playId)?.videoId
        if (videoId != null && NetworkWatch.isOnline(app)) {
            scope.launch { runCatching { autoFillQueueFor(song, videoId) } }
        } else {
            val others = Downloads.items.value.values
                .filter { it.status == com.daydreamin.app.data.download.DownloadStatus.DONE && it.song.playId != song.playId }
                .map { it.song }
                .shuffled()
            _meta.update { it.copy(queue = others) }
        }
    }

    private suspend fun autoFillQueueFor(song: Song, videoId: String, continuing: Boolean = false) {
        val before = _meta.value.queue
        val radioTracks = buildRadioQueue(song, videoId, continuing)

        Log.d(TAG, "up next for '${song.title}': ${radioTracks.size} tracks from its radio")
        if (radioTracks.isNotEmpty() && _meta.value.currentSong?.playId == song.playId) {
            // Songs you queued by hand while this was being put together stay, and stay first.
            val added = _meta.value.queue.filter { q -> before.none { it.playId == q.playId } }
            _meta.update { it.copy(queue = (added + radioTracks).distinctBy { s -> s.playId }) }
            prepareUpcoming()
            persistSnapshotNow()
        }
    }

    /** Keeps the player's own playlist stocked with the next [PREPARE_AHEAD] queue items,
     *  fully resolved and appended (not just a cache-warm), so ExoPlayer is actually buffering
     *  their audio in the background *while the current song plays* — the mechanism behind
     *  gapless transitions, deep enough to survive more than one quick skip in a row.
     *
     *  Reuses whatever's already correctly prepared (the common prefix between what's prepared
     *  and what's now wanted), trims the rest if the queue changed underneath it (a reorder, a
     *  new radio mix landing, a removal), and resolves the remaining slots one at a time, in
     *  order, so a stale in-flight resolve can never land in the wrong player position. A newer
     *  call always supersedes an older one still in flight (tracked via [prepareUpcomingRequestId]). */
    private fun prepareUpcoming() {
        val c = controller ?: return
        if (pendingPlaylistSwaps > 0) return // see pendingPlaylistSwaps — the swap's own tail call will reconcile
        val desired = _meta.value.queue.take(PREPARE_AHEAD)

        var keep = 0
        while (keep < preparedAheadPlayIds.size && keep < desired.size && preparedAheadPlayIds[keep] == desired[keep].playId && sameRecording(desired[keep])) keep++
        if (keep < preparedAheadPlayIds.size) {
            val from = c.currentMediaItemIndex + 1 + keep
            while (c.mediaItemCount > from) c.removeMediaItem(c.mediaItemCount - 1)
            preparedAheadPlayIds.subList(keep, preparedAheadPlayIds.size).clear()
        }

        val missing = desired.drop(keep)
        if (missing.isEmpty()) return

        val requestId = ++prepareUpcomingRequestId
        scope.launch {
            for (song in missing) {
                if (requestId != prepareUpcomingRequestId) return@launch // superseded by a newer call
                val downloaded = downloadedItem(song)
                if (downloaded != null) {
                    val cur = controller ?: return@launch
                    if (_meta.value.queue.getOrNull(preparedAheadPlayIds.size)?.playId != song.playId) return@launch
                    cur.addMediaItem(downloaded)
                    preparedAheadPlayIds.add(song.playId)
                    Log.d(TAG, "prepared ahead downloaded '${song.title}' depth=${preparedAheadPlayIds.size}/$PREPARE_AHEAD")
                    continue
                }
                val resolved = resolveStreamWithRetry(song).getOrNull() ?: continue
                val cur = controller ?: return@launch
                if (requestId != prepareUpcomingRequestId) return@launch
                // The slot this song belongs at must still be exactly where we expect it —
                // avoids racing a user who skipped elsewhere, or another queue change, while
                // this resolve was in flight.
                if (_meta.value.queue.getOrNull(preparedAheadPlayIds.size)?.playId != song.playId) return@launch
                cur.addMediaItem(buildMediaItem(song, resolved))
                preparedAheadPlayIds.add(song.playId)
                preparedResolved[song.playId] = resolved
                preparedAtMs[song.playId] = SystemClock.elapsedRealtime()
                Log.d(TAG, "prepared ahead song='${song.title}' depth=${preparedAheadPlayIds.size}/$PREPARE_AHEAD")
            }
        }
    }

    /** What's lined up for [song] is the recording it asks for (a room's host says which one it found). */
    private fun sameRecording(song: Song): Boolean {
        val lined = preparedResolved[song.playId]?.videoId ?: return true
        return song.videoId == null || song.videoId == lined || YouTubeExtractorService.isDead(song.videoId)
    }

    /** The player itself just advanced to the item [prepareUpcoming] pre-buffered — either the
     *  song ended naturally or we called seekToNextMediaItem() for a manual skip. Either way the
     *  audio transition already happened with no gap; this only syncs our own state to match. */
    private fun onGaplessAdvance(mediaItem: MediaItem?) {
        val previousSong = _meta.value.currentSong
        val queue = _meta.value.queue
        val landedAt = queue.indexOfFirst { it.playId == mediaItem?.mediaId }
        if (landedAt < 0) {
            // The player moved to an item that's no longer in Up Next (the queue changed after it was
            // lined up). Never leave one song playing under another's name: play the queue's next song.
            Log.w(TAG, "player advanced to '${mediaItem?.mediaId}', which isn't in the queue — playing the queue's next song instead")
            val next = queue.firstOrNull()
            if (next != null) startSong(next, queue.drop(1), autoFillQueue = queue.size <= 1) else controller?.pause()
            return
        }
        // Normally the head of the queue; if the player is further along, the songs it passed are dropped too.
        val newCurrent = queue[landedAt]
        if (landedAt > 0) Log.w(TAG, "player advanced to queue position $landedAt — syncing to '${newCurrent.title}'")
        playRequest++ // the player is on this song now; nothing still resolving for an earlier one may land
        Log.d(TAG, "gapless advance to '${newCurrent.title}' (pre-buffered, no resolve/buffer wait)")
        lastKnownGoodSong = newCurrent

        val rest = queue.drop(landedAt + 1)
        val newQueue = if (previousSong != null && previousSong.playId != newCurrent.playId) round.left(previousSong, rest, _meta.value.repeatMode == RepeatMode.ALL) else rest
        val resolved = preparedResolved.remove(newCurrent.playId)
        preparedAtMs.remove(newCurrent.playId)
        if (previousSong != null && previousSong.playId != newCurrent.playId) backStack.addLast(previousSong)

        val qualityLabel = resolved?.let { "${it.codec.uppercase().removePrefix("WEBMA_").removePrefix("M4A_")} · ${it.bitrateKbps} kbps" }
        _meta.update {
            it.copy(
                currentSong = newCurrent,
                queue = newQueue,
                isBuffering = false,
                streamQuality = qualityLabel ?: it.streamQuality,
            )
        }
        _progress.update { PlaybackProgress(positionMs = 0L, durationMs = controller?.duration?.coerceAtLeast(0) ?: 0L) }
        recordStart(newCurrent)
        resolved?.let { r -> app.appScope.launch { TasteProfile.rememberVideoId(newCurrent, r.videoId) } }
        // Everything prepared up to and including this song has now been played or passed.
        val passed = preparedAheadPlayIds.indexOf(newCurrent.playId)
        if (passed >= 0) preparedAheadPlayIds.subList(0, passed + 1).clear() else preparedAheadPlayIds.clear()

        // Drop whatever's already been played from the player's own list — otherwise it just
        // keeps growing by one item per song for the entire session instead of always staying
        // "current + up to PREPARE_AHEAD prepared".
        controller?.let { c -> repeat(c.currentMediaItemIndex) { c.removeMediaItem(0) } }

        if (newQueue.isNotEmpty()) {
            // Tops back up to PREPARE_AHEAD — reuses whatever's already prepared (the item that
            // used to be "2 ahead" is now "1 ahead") and only resolves the newly-opened slot.
            prepareUpcoming()
        } else if (resolved != null) {
            // Queue ran dry — refill exactly like a fresh playSong() would, from this song's
            // own related tracks/radio mix, so a long listening session never stalls out.
            _meta.update { it.copy(queue = resolved.related.map { t -> t.toSong() }.filterNot { s -> s.playId == newCurrent.playId }) }
            scope.launch { autoFillQueueFor(newCurrent, resolved.videoId, continuing = true) }
        } else if (Downloads.isDownloaded(newCurrent.playId)) {
            // A downloaded song has no lookup to borrow related songs from: its radio, or other downloads offline.
            fillQueueAfterDownloaded(newCurrent)
        }
        persistSnapshotSoon()
    }

    actual fun playFromList(songs: List<Song>, startIndex: Int) {
        if (songs.isEmpty()) return
        val start = startIndex.coerceIn(songs.indices)
        val target = songs[start]
        val rest = songs.subList(start + 1, songs.size)
        playSong(target, queueContext = rest, autoFillQueue = rest.isEmpty())
    }

    actual fun togglePlayPause() {
        val c = controller ?: return
        // While a song loads, what's in the player is the one before it: playing that would be wrong.
        if (loadingAnother) { startPaused = !startPaused; _meta.update { it.copy(isBuffering = !startPaused) }; return }
        if (comingIn) { cueing?.cancel(); c.pause(); return }
        // (Waiting for the connection counts as playing: the button says pause.)
        if (c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING)) { c.pause(); return }
        if (Followed.comeBack?.invoke() == true) return
        val song = _meta.value.currentSong
        // The song on screen may have nothing loaded behind it: a restore that ran while offline
        // (or while Android had cut the app's network), or a song that stopped on an error. play()
        // alone does nothing then — the Play button just looked dead — so fetch it again and resume.
        val nothingLoaded = c.mediaItemCount == 0 || c.playbackState == Player.STATE_IDLE
        if (song != null && nothingLoaded && !_meta.value.isBuffering) {
            _meta.update { it.copy(isBuffering = true, error = null) }
            recoverCurrentSong(song, _progress.value.positionMs, playWhenReady = true)
            return
        }
        // Still restoring: play once it's in. Playing an empty player now would end it at once, and
        // the player would take that for the end of the song and move on to the next one.
        if (song != null && c.mediaItemCount == 0 && pendingStartIsRestore) { playWhenRestored = true; return }
        c.play()
    }

    /** Used by [SleepTimer] — pauses only if something is actually playing. */
    actual fun togglePlayPauseIfPlaying() {
        if (loadingAnother) { if (!startPaused) togglePlayPause(); return }
        if (comingIn) { togglePlayPause(); return }
        controller?.takeIf { it.playWhenReady }?.pause()
    }

    actual fun seekTo(ms: Long) {
        aligning?.cancel()
        // (Dragged while it was coming in: it plays from there.)
        if (comingIn) { cueing?.cancel(); controller?.play() }
        controller?.seekTo(ms)
        _progress.update { it.copy(positionMs = ms) }
        persistSnapshotSoon()
    }

    /** (Asked of the player itself: the controller works its answer out from the last time it was told, which is off by up to a tenth of a second after a start.) */
    actual fun heardAtMs(): Long? = (PlaybackService.audible ?: controller)?.takeIf { it.currentMediaItem?.mediaId == _meta.value.currentSong?.playId }?.currentPosition

    private var aligning: Job? = null
    /** A touch faster or slower for a few seconds, at the same pitch: 4% isn't heard, and nothing is skipped. */
    actual fun alignBy(ms: Long): Long? {
        val c = controller ?: return null
        if (kotlin.math.abs(ms) > 200 || !c.isPlaying) return null // (further, going there is quicker than easing into it)
        aligning?.cancel()
        val takes = kotlin.math.abs(ms) * 25
        aligning = scope.launch {
            c.setPlaybackSpeed(if (ms > 0) 1.04f else 0.96f)
            try { delay(takes) } finally { c.setPlaybackSpeed(1f) }
        }
        return takes
    }

    /** History first, then the play count — in one coroutine, so the two never disagree about order. */
    private fun recordStart(song: Song) {
        SessionTaste.started(song)
        app.appScope.launch {
            app.prefs.pushHistory(song)
            TasteProfile.recordPlay(song)
            app.prefs.countPlay()
        }
    }

    /** A song you started hearing and skipped within seconds is a "not this" — a buffering song you gave up on isn't. */
    private fun noteEarlySkip() {
        val song = _meta.value.currentSong ?: return
        val position = controller?.currentPosition ?: _progress.value.positionMs
        val duration = controller?.duration?.takeIf { it > 0 } ?: _progress.value.durationMs
        if (position in EARLY_SKIP_MIN_MS until EARLY_SKIP_MAX_MS && (duration <= 0 || duration > 60_000)) {
            SessionTaste.skipped(song)
            app.appScope.launch { TasteProfile.recordSkip(song) }
        }
    }

    actual fun next() {
        noteEarlySkip()
        moveOn()
    }

    actual fun moveOn(entry: Entry?) {
        val c = controller
        // The song ended by itself just now, and the player is in the next one already: another skip would go past it.
        val there = (PlaybackService.audible ?: c)?.currentMediaItem?.mediaId
        if (pendingPlaylistSwaps == 0 && there != null && there != _meta.value.currentSong?.playId && _meta.value.queue.firstOrNull()?.playId == there) return
        if (c != null && preparedAheadPlayIds.isNotEmpty() && c.mediaItemCount > c.currentMediaItemIndex + 1) {
            playRequest++ // anything still resolving for the song we're leaving must not land
            c.seekToNextMediaItem() // already buffered — instant, onMediaItemTransition syncs state
            if (entry != null) scope.launch { cue(entry) } // (once that has been synced)
        } else {
            scope.launch { advance(userInitiated = true, entry) }
        }
    }

    private fun advance(userInitiated: Boolean, entry: Entry? = null) {
        val s = _meta.value
        when {
            s.repeatMode == RepeatMode.ONE && !userInitiated -> {
                controller?.seekTo(0)
                controller?.play()
            }
            s.queue.isNotEmpty() -> {
                val nextSong = s.queue.first()
                val remaining = s.queue.drop(1)
                startSong(nextSong, remaining, autoFillQueue = remaining.isEmpty(), entry = entry)
            }
            s.repeatMode == RepeatMode.ALL && s.currentSong != null -> {
                startSong(s.currentSong, emptyList(), autoFillQueue = true)
            }
            else -> controller?.pause()
        }
    }

    actual fun previous() {
        val c = controller
        if (c != null && c.currentPosition > 3000) {
            c.seekTo(0)
            return
        }
        val prevSong = backStack.removeLastOrNull() ?: return
        val current = _meta.value.currentSong
        val requeue = if (current != null) listOf(current) + _meta.value.queue else _meta.value.queue
        // startSong() pushes `current` back onto backStack; pop it again so previous() doesn't grow the stack.
        startSong(prevSong, requeue, autoFillQueue = false)
        backStack.removeLastOrNull()
    }

    actual fun toggleShuffle() {
        _meta.update { it.copy(shuffle = !it.shuffle, queue = if (!it.shuffle) it.queue.shuffled() else it.queue) }
        prepareUpcoming()
        persistSnapshotSoon()
    }

    actual fun cycleRepeat() {
        setRepeat(
            when (_meta.value.repeatMode) {
                RepeatMode.OFF -> RepeatMode.ALL
                RepeatMode.ALL -> RepeatMode.ONE
                RepeatMode.ONE -> RepeatMode.OFF
            },
        )
    }

    actual fun setRepeat(mode: RepeatMode) {
        scope.launch { // (the player may only be touched from the main thread)
            val was = _meta.value.repeatMode
            if (was == mode) return@launch
            _meta.update { m ->
                val queue = if ((was == RepeatMode.ALL) != (mode == RepeatMode.ALL)) round.turned(mode == RepeatMode.ALL, m.currentSong, m.queue) else m.queue
                m.copy(repeatMode = mode, queue = queue)
            }
            applyRepeat()
            prepareUpcoming()
            persistSnapshotSoon()
        }
    }

    /**
     * Repeat one is the player's to do: the songs after this one are already lined up in it, and it
     * moves on to them by itself unless it's told to play this one again.
     */
    private fun applyRepeat() {
        controller?.repeatMode = if (_meta.value.repeatMode == RepeatMode.ONE) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    /** Moves the queue item at [from] to [to] (e.g. a drag-reorder in the Queue screen) and
     *  reconciles the gapless pre-buffer if the reorder changed what's actually next — the
     *  player's own playlist otherwise wouldn't know the "next" song changed. */
    actual fun moveQueueItem(from: Int, to: Int) {
        val current = _meta.value.queue
        if (from !in current.indices || to !in current.indices || from == to) return
        val reordered = current.toMutableList().apply { add(to, removeAt(from)) }
        _meta.update { it.copy(queue = reordered) }
        prepareUpcoming()
        persistSnapshotSoon()
    }

    /** A song can be in the queue only once: the prepared-ahead bookkeeping, the resolve maps
     *  and [onGaplessAdvance]'s media-id matching are all keyed by playId, and the Queue screen
     *  keys its list the same way — a duplicate here crashed the app outright (LazyColumn:
     *  `Key "..." was already used`). Adding something already queued is simply a no-op. */
    actual fun addToQueue(song: Song) {
        if (_meta.value.queue.any { it.playId == song.playId }) return
        _meta.update { it.copy(queue = it.queue + song) }
        prepareUpcoming()
        persistSnapshotSoon()
    }

    actual fun removeFromQueue(song: Song) {
        _meta.update { it.copy(queue = it.queue.filterNot { q -> q.playId == song.playId }) }
        prepareUpcoming()
        persistSnapshotSoon()
    }

    actual fun clearQueue() {
        _meta.update { it.copy(queue = emptyList()) }
        prepareUpcoming()
        persistSnapshotSoon()
    }

    actual fun setQueue(songs: List<Song>) {
        scope.launch { // (the player may only be touched from the main thread)
            _meta.update { m -> m.copy(queue = songs.distinctBy { it.playId }.filterNot { it.playId == m.currentSong?.playId }) }
            prepareUpcoming()
            persistSnapshotSoon()
        }
    }

    actual fun playQueueItemAt(index: Int) {
        val q = _meta.value.queue
        if (index !in q.indices) return
        val target = q[index]
        val remaining = q.toMutableList().apply { removeAt(index) }
        startSong(target, remaining, autoFillQueue = remaining.isEmpty())
    }

    actual fun consumeError() {
        _meta.update { it.copy(error = null) }
    }
}
