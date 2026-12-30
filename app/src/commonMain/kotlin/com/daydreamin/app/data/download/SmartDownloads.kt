package com.daydreamin.app.data.download

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.recommend.SavedVibe
import com.daydreamin.app.data.recommend.Vibes
import com.daydreamin.app.platform.Log
import com.daydreamin.app.player.PlayerController
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Your mix and the vibes you made last, kept on the device and renewed each night, so there's always something to play offline. */
object SmartDownloads {
    private const val FROM_MIX = 25
    private const val FROM_EACH_VIBE = 12
    private const val VIBES = 2

    suspend fun renewIfDue() { if (System.currentTimeMillis() - AppGraph.prefs.smartDownloadsAt.first() > 20 * 60 * 60_000L) renew() }

    /** Chooses tonight's songs. The ones from last night that aren't chosen again are removed; nothing you downloaded yourself is touched. */
    suspend fun renew(): Boolean {
        val prefs = AppGraph.prefs
        if (!prefs.smartDownloads.first()) return false
        val mix = withTimeoutOrNull(60_000) { AppGraph.homeFeed.refreshIfNeeded(); AppGraph.homeFeed.feed.first { it != null } }?.mix.orEmpty()
        val chosen = choose(mix, Vibes.state.value.recent)
        // Nothing to go on (offline, or a new library): keep last night's.
        if (chosen.isEmpty()) return false
        // The song that's on stays until it has finished.
        val on = PlayerController.meta.value.currentSong?.playId
        prefs.setSmartDownloadedSongs((chosen + prefs.smartDownloadedSongs.first().filter { it.playId == on }).distinctBy { it.playId })
        Log.i("SmartDownloads", "keeping ${chosen.size} songs")
        return true
    }

    internal fun choose(mix: List<Song>, vibes: List<SavedVibe>): List<Song> =
        (mix.take(FROM_MIX) + vibes.sortedByDescending { it.madeAtMs }.take(VIBES).flatMap { it.songs.take(FROM_EACH_VIBE) })
            .filter { it.playId.isNotBlank() }.distinctBy { it.playId }
}
