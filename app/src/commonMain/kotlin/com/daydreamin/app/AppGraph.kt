package com.daydreamin.app

import kotlinx.coroutines.launch
import com.daydreamin.app.data.prefs.AppPreferences
import com.daydreamin.app.data.recommend.HomeFeedRepository
import com.daydreamin.app.data.repository.MusicRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * The app's long-lived pieces, shared by every screen on every platform. Each platform's startup
 * (Android: DaydreaminApp.onCreate) calls [init] before any screen is shown.
 */
object AppGraph {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val repository = MusicRepository()

    /** Where the app keeps its own files (library cache, taste profile, avatar). */
    lateinit var filesDir: File
        private set
    lateinit var prefs: AppPreferences
        private set

    /** Home's personal recommendations — see [HomeFeedRepository]. */
    lateinit var homeFeed: HomeFeedRepository
        private set

    /** Process start — the reference point for the "time to X" startup logs. */
    var processStartAtMs: Long = 0L
        private set

    fun init(filesDir: File, prefs: AppPreferences, processStartAtMs: Long) {
        this.filesDir = filesDir
        this.prefs = prefs
        this.processStartAtMs = processStartAtMs
        com.daydreamin.app.data.taste.ListeningLog.init(filesDir)
        com.daydreamin.app.data.recommend.Vibes.init(filesDir)
        com.daydreamin.app.data.cloud.Account.init(filesDir)
    }

    fun startHomeFeed() {
        homeFeed = HomeFeedRepository().also { it.start() }
        com.daydreamin.app.data.taste.ListeningLog.track(appScope)
        com.daydreamin.app.data.scrobble.Scrobbler.start(appScope)
        com.daydreamin.app.data.recommend.NewReleases.init()
        com.daydreamin.app.data.devices.MyDevices.start(filesDir)
        appScope.launch { com.daydreamin.app.data.together.ListenTogether.tidyUp() }
        com.daydreamin.app.player.WeakConnection.follow(appScope)
        com.daydreamin.app.data.download.DownloadCheck.start(appScope)
    }

    /** What's on Home right now, if it has got that far. */
    val homeFeedOrNull: com.daydreamin.app.data.recommend.HomeFeed? get() = if (::homeFeed.isInitialized) homeFeed.feed.value else null

    /** Home has something real to show — your mix, or what's popular where you are. */
    fun homeFeedReady(): Boolean = homeFeed.feed.value != null
}
