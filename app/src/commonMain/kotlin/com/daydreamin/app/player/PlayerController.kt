package com.daydreamin.app.player

import com.daydreamin.app.data.model.Song
import kotlinx.coroutines.flow.StateFlow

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

    fun playSong(song: Song, queueContext: List<Song> = emptyList(), autoFillQueue: Boolean = true)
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
    fun previous()
    fun toggleShuffle()
    fun cycleRepeat()
    fun moveQueueItem(from: Int, to: Int)
    fun addToQueue(song: Song)
    fun removeFromQueue(song: Song)
    fun clearQueue()
    /** Up Next becomes [songs]; the song that's on plays on. */
    fun setQueue(songs: List<Song>)
    fun playQueueItemAt(index: Int)
    fun consumeError()
}
