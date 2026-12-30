package com.daydreamin.app.ui.screens.home

import com.daydreamin.app.platform.elapsedRealtime
import com.daydreamin.app.platform.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.prefs.Playlist
import com.daydreamin.app.data.recommend.HomeFeed
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.player.PlayerController
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException

private const val TAG = "StartupTiming"

/** [accent] is the mood's signature color — shown as the light strip on its tile. */
data class MoodCard(val title: String, val query: String, val accent: Long)

val moodCards = listOf(
    MoodCard("Chill", "chill vibes", 0xFF7FB2FF),
    MoodCard("Late Night", "late night drive songs", 0xFFA78BFA),
    MoodCard("Focus", "study focus beats", 0xFF5EEAD4),
    MoodCard("Workout", "gym workout", 0xFFFF7A7A),
    MoodCard("Romance", "romantic love songs", 0xFFF472B6),
    MoodCard("Party", "party dance", 0xFFFBBF24),
    MoodCard("Devotional", "devotional bhajan kirtan", 0xFFFDBA74),
    MoodCard("Feel Good", "feel good happy songs", 0xFF86EFAC),
)

class HomeViewModel : ViewModel() {
    private val app = AppGraph
    private val repo = app.repository

    val feed: StateFlow<HomeFeed?> = app.homeFeed.feed
    val refreshing: StateFlow<Boolean> = app.homeFeed.refreshing
    val hasTaste: StateFlow<Boolean?> = app.homeFeed.hasTaste
    val feedFailed: StateFlow<Boolean> = app.homeFeed.failed

    /** Most recent first — feeds "Recently played". */
    val history: StateFlow<List<Song>> = app.prefs.history
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val liked: StateFlow<List<Song>> = app.prefs.likedSongs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val playlists: StateFlow<List<Playlist>> = app.prefs.playlists
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        Log.d(TAG, "HomeViewModel created at +${elapsedRealtime() - app.processStartAtMs}ms since process start")
        // Chart songs come without a YouTube video yet; warm up the likeliest taps so they start instantly.
        viewModelScope.launch {
            feed.filterNotNull().distinctUntilChangedBy { it.generatedAtMs }.collect { f -> if (f.isPopular) prefetchTop(f.topPicks) }
        }
    }

    /** "New mix" / retry — rebuilds Home now. Runs in the app's scope so leaving Home doesn't cancel it. */
    fun refreshMix() {
        app.appScope.launch { app.homeFeed.refresh() }
    }

    /**
     * Speculatively resolves the top few visible songs so tapping one feels instant. The very top
     * one also gets its first ~20s of audio pre-buffered — the single most likely tap.
     */
    private fun prefetchTop(songs: List<Song>) {
        viewModelScope.launch {
            songs.take(3).forEachIndexed { index, song ->
                song.videoId?.let(YouTubeExtractorService::prefetch) ?: YouTubeExtractorService.prefetchSong(song.artist, song.title, song.duration)
                if (index == 0) PlayerController.warmUp(song)
                delay(250)
            }
        }
    }
}
