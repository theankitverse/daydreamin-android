package com.daydreamin.app.player

import com.daydreamin.app.data.model.Song
import kotlinx.coroutines.flow.StateFlow

/**
 * How a song comes in when it plays in step with another device: the player goes a little ahead of
 * the other, gets ready there in silence, and starts at the moment the other gets there too. Asked
 * as it goes, on the player's thread, as the other device may have moved meanwhile.
 */
class Entry(
    /** Where to go, for being ready there in this many ms. */
    val atMs: (readyInMs: Long) -> Long,
    /** False: be ready there, but wait for play. */
    val plays: () -> Boolean,
    /** In how many ms a place in the song is to be heard; negative when it should have been already. */
    val startsIn: (positionMs: Long) -> Long = { 0 },
)

/** What this player takes from the one it follows, instead of its own settings, so that both change songs in the same way at the same moment. */
object Followed {
    /** How long songs cross over; null while it follows no one. */
    val fadeMs = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    /** Play, pressed after a pause of your own: true if it comes back in where the other one is, so the player mustn't start from where it stopped. On the main thread. */
    @kotlin.concurrent.Volatile var comeBack: (() -> Boolean)? = null
}

/**
 * The single owner of playback state for the whole app. Screens read [meta] / [progress] and call
 * these functions; each platform plays the audio its own way (Android: Media3 in a foreground
 * service; desktop: its own decoder).
 */
expect object PlayerController {
    val meta: StateFlow<PlaybackMeta>
    val progress: StateFlow<PlaybackProgress>

    /** Playing, or would be if the song had loaded. Asked on the main thread. */
    val wantsToPlay: Boolean

    /** Safe to call from anywhere, any number of times — sets up the player if it isn't yet. */
    fun ensureConnected()
    fun disconnect()

    /** Returns once playback can be asked for (a cold start has to connect first). */
    suspend fun awaitReady()

    /** Warms the first seconds of [song] so tapping it starts at once (Home's top pick). */
    suspend fun warmUp(song: Song)

    /** [entry]: how it comes in when it's played in step with another device; otherwise from the top, at once. */
    fun playSong(song: Song, queueContext: List<Song> = emptyList(), autoFillQueue: Boolean = true, entry: Entry? = null)
    /** The song that's still loading comes in by [entry] instead of at once. False when it's too late for that. Asked on the main thread. */
    fun hold(entry: Entry): Boolean
    fun playFromList(songs: List<Song>, startIndex: Int)
    fun togglePlayPause()
    fun togglePlayPauseIfPlaying()
    fun seekTo(ms: Long)

    /** Where the sound coming out is this instant, on the main thread ([progress] is only as fresh as its last tick). Null while the song on screen isn't the one loaded. */
    fun heardAtMs(): Long?
    /**
     * Gets [ms] ahead (or, negative, back) without a break you'd notice, for playing in step with
     * another device. Returns how long that takes, or null when it's too far: then it has to be a seek.
     */
    fun alignBy(ms: Long): Long?
    fun next()
    /** The next song, because the device this one follows went there: no judgement on the one that was on. */
    fun moveOn(entry: Entry? = null)

    /** The song that's on: over to where [entry] says, playing (or waiting) as it says. */
    fun cue(entry: Entry)
    /** The last song the player left by itself because it wouldn't play here. */
    val gaveUpOn: String?
    fun previous()
    fun toggleShuffle()
    fun cycleRepeat()
    fun setRepeat(mode: RepeatMode)
    fun moveQueueItem(from: Int, to: Int)
    fun addToQueue(song: Song)
    fun removeFromQueue(song: Song)
    fun clearQueue()
    /** Up Next becomes [songs]; the song that's on plays on. */
    fun setQueue(songs: List<Song>)
    fun playQueueItemAt(index: Int)
    fun consumeError()
}
