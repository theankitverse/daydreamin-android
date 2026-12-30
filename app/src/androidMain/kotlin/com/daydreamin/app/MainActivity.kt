package com.daydreamin.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntRect
import com.daydreamin.app.ui.screens.intro.LaunchIcon
import com.daydreamin.app.ui.screens.intro.LaunchIntro
import com.daydreamin.app.ui.screens.onboarding.OnboardingScreen
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.daydreamin.app.ui.navigation.AppNavHost
import com.daydreamin.app.ui.theme.DaydreaminTheme
import com.daydreamin.app.ui.theme.accentByName

class MainActivity : ComponentActivity() {

    /**
     * The launch icon as the system drew it, and where — handed from the system launch screen to
     * [LaunchIntro]. Set in one write (never the bitmap and the bounds separately): [LaunchIntro]
     * waits on this single value, so the logo and its wordmark animation always start together.
     */
    private var introIcon by mutableStateOf<LaunchIcon?>(null)

    /** The system splash has actually left the screen — [LaunchIntro]'s clock starts from here. */
    private var splashGone by mutableStateOf(false)

    /**
     * The launcher icon drawn the way the launch screen draws it: the adaptive icon (background +
     * foreground, clipped to this device's icon shape) filling the icon view. Drawn ourselves
     * rather than copied from the view, which on Android 12+ may be a surface we can't read.
     */
    private var askedForNotifications = false
    private fun askForNotifications() {
        if (askedForNotifications) return
        askedForNotifications = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun renderLauncherIcon(width: Int, height: Int): ImageBitmap? = runCatching {
        val drawable = ContextCompat.getDrawable(this, R.mipmap.ic_launcher) ?: return null
        val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(android.graphics.Canvas(bitmap))
        bitmap.asImageBitmap()
    }.getOrNull()

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onStart() {
        super.onStart()
        com.daydreamin.app.data.devices.MyDevices.onScreen.value = true
        com.daydreamin.app.data.download.Downloads.onAppVisible()
        // The process can live for days (music keeps it running), so coming back checks for updates again.
        com.daydreamin.app.data.update.UpdateChecker.recheckIfStale(DaydreaminApp.instance.appScope)
    }

    override fun onStop() {
        super.onStop()
        com.daydreamin.app.data.devices.MyDevices.onScreen.value = false
    }

    /**
     * 90/120 Hz screens: some phones keep apps at 60 Hz unless the window asks for more. Picks the
     * screen's fastest mode at its current resolution; the system still lowers it in battery saver.
     */
    private fun preferFastestRefreshRate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        @Suppress("DEPRECATION")
        val display = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay) ?: return
        val current = display.mode
        val fastest = display.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        if (fastest.refreshRate > current.refreshRate + 1f) {
            window.attributes = window.attributes.also { it.preferredDisplayModeId = fastest.modeId }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.daydreamin.app.data.share.IncomingLinks.showPlayer = { com.daydreamin.app.ui.components.PlayerSheet.openRequested = true }
        if (savedInstanceState == null) { handleOpenPlayer(intent); handleImport(intent) }
        // The system launch screen can only show the still icon, so it hands over as soon as the
        // app can draw: we note exactly where it drew the icon and draw the same icon there
        // ourselves, then LaunchIntro animates the wordmark in beneath it and waits for Home's
        // songs (being fetched since the process started — DaydreaminApp.homeFeed).
        val splash = installSplashScreen()

        // Render the icon ourselves, centered at the platform's splash-icon size, before the first
        // frame — so the intro's first frame already has it even when the system never reports
        // where it drew its own. When it does (below), that exact position replaces this one while
        // the system splash is still covering the screen.
        val density = resources.displayMetrics.density
        val fallbackPx = (com.daydreamin.app.ui.screens.intro.SPLASH_ICON_DP * density).toInt()
        val fallbackLeft = (resources.displayMetrics.widthPixels - fallbackPx) / 2
        val fallbackTop = (resources.displayMetrics.heightPixels - fallbackPx) / 2
        renderLauncherIcon(fallbackPx, fallbackPx)?.let { bmp ->
            introIcon = LaunchIcon(bmp, IntRect(fallbackLeft, fallbackTop, fallbackLeft + fallbackPx, fallbackTop + fallbackPx))
        }

        splash.setOnExitAnimationListener { provider ->
            // Launches not started from the home screen (a notification, a link, `am start`) can get a
            // plain launch screen with no icon at all — and then iconView throws. The eager render
            // above already covers that case.
            val iconView = runCatching { provider.iconView }.getOrNull()
            if (iconView != null && iconView.width > 0 && iconView.height > 0) {
                val at = IntArray(2).also { iconView.getLocationInWindow(it) }
                val bounds = IntRect(at[0], at[1], at[0] + iconView.width, at[1] + iconView.height)
                renderLauncherIcon(iconView.width, iconView.height)?.let { bmp -> introIcon = LaunchIcon(bmp, bounds) }
            }
            // Let our copy of the icon draw underneath first (two frames), so there's never a frame
            // between the system screen leaving and the intro's icon appearing.
            window.decorView.postOnAnimation {
                window.decorView.postOnAnimation {
                    provider.remove()
                    splashGone = true
                }
            }
        }
        super.onCreate(savedInstanceState)
        // Transparent, light-icon system bars on every API level (Android 15+ enforces
        // edge-to-edge anyway; this makes older versions behave the same).
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        preferFastestRefreshRate()

        // Only a fresh launch plays the intro — not a rotation or a return from the background.
        val coldStart = savedInstanceState == null
        setContent {
            val accentName by DaydreaminApp.instance.prefs.accentName.collectAsState(initial = "Violet")
            var showIntro by rememberSaveable { mutableStateOf(coldStart) }
            // Held back while the intro's letters animate — see LaunchIntro.
            var contentMounted by rememberSaveable { mutableStateOf(!coldStart) }
            // null until the store has been read — nothing is shown over Home until we know.
            val onboarded by DaydreaminApp.instance.prefs.onboarded.collectAsState(initial = null)
            val scope = rememberCoroutineScope()
            // Asked for once the user can see what it's for (after setup and the intro), not over them.
            LaunchedEffect(onboarded, showIntro) {
                if (onboarded == true && !showIntro && DaydreaminApp.instance.prefs.claimNotificationAsk()) askForNotifications()
            }
            DaydreaminTheme(accent = accentByName(accentName)) {
                Box(Modifier.fillMaxSize()) {
                    // Home composes underneath the intro once its letters have landed, so it's drawn
                    // and ready by the time the intro fades — except during first-run setup, which
                    // must own every touch (and the screen reader) until it's done.
                    if (contentMounted) {
                        if (onboarded == true) AppNavHost()
                        if (onboarded == false) {
                            OnboardingScreen(onDone = { scope.launch { DaydreaminApp.instance.prefs.setOnboarded() } })
                        }
                    }
                    if (showIntro) {
                        LaunchIntro(
                            icon = introIcon,
                            splashGone = { splashGone },
                            isReady = { DaydreaminApp.instance.homeFeedReady() },
                            onMountContent = { contentMounted = true },
                            onFinished = { showIntro = false },
                        )
                    }
                }
            }
        }
    }

    // The app is already open (singleTop) and the player notification was tapped.
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleOpenPlayer(intent)
        handleImport(intent)
    }

    /** A playlist file opened with the app, or a link or file shared to it. */
    private fun handleImport(intent: android.content.Intent?) {
        when (intent?.action) {
            android.content.Intent.ACTION_VIEW -> intent.data?.let {
                if (!com.daydreamin.app.data.share.IncomingLinks.open(it.toString())) com.daydreamin.app.data.library.PlaylistImport.import(com.daydreamin.app.platform.PickedFile(it))
            }
            android.content.Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val file = intent.getParcelableExtra<android.net.Uri>(android.content.Intent.EXTRA_STREAM)
                if (file != null) com.daydreamin.app.data.library.PlaylistImport.import(com.daydreamin.app.platform.PickedFile(file))
                else intent.getStringExtra(android.content.Intent.EXTRA_TEXT)?.let {
                    if (!com.daydreamin.app.data.share.IncomingLinks.open(it)) com.daydreamin.app.ui.components.ImportFlow.show(it)
                }
            }
        }
    }

    private fun handleOpenPlayer(intent: android.content.Intent?) {
        if (intent?.action == ACTION_OPEN_PLAYER) com.daydreamin.app.ui.components.PlayerSheet.openRequested = true
    }

    companion object {
        /** From the player notification, lock screen player and Dynamic Island: open on Now Playing. */
        const val ACTION_OPEN_PLAYER = "com.daydreamin.app.OPEN_PLAYER"
    }
}
