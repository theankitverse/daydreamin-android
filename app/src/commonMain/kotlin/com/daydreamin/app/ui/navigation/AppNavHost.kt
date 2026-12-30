package com.daydreamin.app.ui.navigation

import com.daydreamin.app.platform.elapsedRealtime
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.daydreamin.app.ui.theme.daydreamGlassStyle
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import com.daydreamin.app.ui.theme.BgBase
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.statusBarsPadding
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.daydreamin.app.player.PlayerController
import com.daydreamin.app.ui.components.AppDrawerContent
import com.daydreamin.app.ui.components.DaydreaminBottomBar
import com.daydreamin.app.ui.components.MiniPlayer
import com.daydreamin.app.ui.screens.home.HomeScreen
import com.daydreamin.app.ui.screens.library.LibraryScreen
import com.daydreamin.app.ui.components.PlayerSheet
import com.daydreamin.app.ui.screens.library.LibraryLaunch
import com.daydreamin.app.ui.components.ToastHost
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.ui.graphics.graphicsLayer
import com.daydreamin.app.ui.screens.nowplaying.NowPlayingScreen
import com.daydreamin.app.ui.screens.profile.ProfileScreen
import com.daydreamin.app.ui.screens.profile.StatisticsScreen
import com.daydreamin.app.ui.screens.queue.QueueScreen
import com.daydreamin.app.ui.screens.search.SearchScreen
import com.daydreamin.app.ui.screens.search.SearchFocus
import com.daydreamin.app.ui.screens.settings.SettingsScreen
import com.daydreamin.app.ui.screens.themecustomize.ThemeCustomizeScreen
import kotlinx.coroutines.launch

/** Wider than this, the desktop app shows a sidebar instead of the bottom tabs and the slide-out menu. */
private val SidebarMinWidth = 840.dp
private val SidebarWidth = 264.dp

/** [startRoute]: the page shown first — Home, except when rendering a page on its own (desktop --snapshot). */
@Composable
fun AppNavHost(startRoute: String = Dest.HOME) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        AppNavHost(wide = com.daydreamin.app.platform.isDesktop && maxWidth >= SidebarMinWidth, startRoute = startRoute)
    }
}

@Composable
private fun AppNavHost(wide: Boolean, startRoute: String) {
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val onTab = currentRoute in Dest.bottomNavRoutes
    // While Now Playing grows out of the mini player, the chrome stays on screen fading out
    // (the route has already changed, but the flight hasn't finished).
    val showChrome = currentRoute in Dest.pagesWithPlayer || (currentRoute == Dest.NOW_PLAYING && PlayerSheet.morphInProgress) ||
        // With a sidebar, every page is a place you navigate to, so the player bar stays under all of them.
        (wide && currentRoute != Dest.NOW_PLAYING && currentRoute != Dest.QUEUE)
    val hazeState = remember { HazeState() }
    val glassStyle = daydreamGlassStyle()
    val chromeStyle = remember {
        HazeStyle(backgroundColor = BgBase, tints = listOf(HazeTint(Color.Black.copy(alpha = 0.55f))), blurRadius = 28.dp, noiseFactor = 0.05f, fallbackTint = com.daydreamin.app.ui.theme.GlassFallback)
    }

    PlayerController.ensureConnected()

    // Once the player has fully closed (not just stepped aside for the queue), its card is let go.
    val playerGone by remember(currentRoute) {
        androidx.compose.runtime.derivedStateOf { currentRoute != Dest.NOW_PLAYING && currentRoute != Dest.QUEUE && PlayerSheet.expansion == 0f }
    }
    LaunchedEffect(playerGone) { if (playerGone) PlayerSheet.releaseBackdrop() }

    fun closeDrawer() = scope.launch { drawerState.close() }

    // The page under the player, recorded as it draws (see PlayerSheet.backdrop). Recording is
    // just keeping its drawing commands; drawing it costs the same as drawing the page itself.
    val pageLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val openPlayer: () -> Unit = remember(navController) {
        {
            PlayerSheet.requestMorphOpen()
            if (PlayerSheet.isMorphPending && !PlayerSheet.backdropHeld) {
                PlayerSheet.backdropHeld = true
                scope.launch {
                    // Older phones can't copy some images (hardware bitmaps) this way: no card, just the dark room.
                    val page = runCatching { pageLayer.toImageBitmap() }.getOrNull()
                    if (PlayerSheet.backdropHeld) PlayerSheet.backdrop = page
                }
            }
            navController.navigate(Dest.NOW_PLAYING)
        }
    }

    // Back closes an open drawer instead of leaving the app from underneath it.
    com.daydreamin.app.platform.BackHandler(enabled = drawerState.isOpen) { closeDrawer() }

    // On gesture-navigation phones, a sideways swipe across a shelf that starts near the left edge
    // is the system Back gesture — and Back on Home closed the app, which looked exactly like a
    // crash. Home now asks for a second Back within a couple of seconds before leaving.
    var lastBackOnHomeMs by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    // (A phone thing: there's no swipe to trip over on a computer, and Esc on Home just does nothing.)
    com.daydreamin.app.platform.BackHandler(enabled = !com.daydreamin.app.platform.isDesktop && currentRoute == Dest.HOME && !drawerState.isOpen && lastBackOnHomeMs == 0L) {
        lastBackOnHomeMs = elapsedRealtime()
        com.daydreamin.app.ui.components.Toaster.show("Swipe back again to exit")
    }
    androidx.compose.runtime.LaunchedEffect(lastBackOnHomeMs) {
        if (lastBackOnHomeMs != 0L) { kotlinx.coroutines.delay(2_000); lastBackOnHomeMs = 0L }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = onTab && !wide,
        drawerContent = {
            AppDrawerContent(
                hazeState = hazeState,
                glassStyle = glassStyle,
                currentRoute = currentRoute,
                onHome = { closeDrawer(); navController.navigateTopLevel(Dest.HOME) },
                onSearch = { closeDrawer(); navController.navigateTopLevel(Dest.SEARCH) },
                onLibrary = { closeDrawer(); navController.navigateTopLevel(Dest.LIBRARY) },
                onVibe = { closeDrawer(); com.daydreamin.app.ui.screens.vibe.Vibe.ask() },
                onProfile = { closeDrawer(); navController.navigateTopLevel(Dest.PROFILE) },
                onStatistics = { closeDrawer(); navController.navigate(Dest.STATISTICS) },
                onTheme = { closeDrawer(); navController.navigate(Dest.THEME_CUSTOMIZE) },
                onSettings = { closeDrawer(); navController.navigate(Dest.SETTINGS) },
            )
        },
    ) {
     Box(Modifier.fillMaxSize()) {
      Row(Modifier.fillMaxSize()) {
        if (wide) {
            AppDrawerContent(
                hazeState = hazeState,
                glassStyle = glassStyle,
                currentRoute = currentRoute,
                onHome = { navController.navigateTopLevel(Dest.HOME) },
                onSearch = { navController.navigateTopLevel(Dest.SEARCH) },
                onLibrary = { navController.navigateTopLevel(Dest.LIBRARY) },
                onVibe = { com.daydreamin.app.ui.screens.vibe.Vibe.ask() },
                onProfile = { navController.navigateTopLevel(Dest.PROFILE) },
                onStatistics = { navController.navigateFromSidebar(Dest.STATISTICS) },
                onTheme = { navController.navigateFromSidebar(Dest.THEME_CUSTOMIZE) },
                onSettings = { navController.navigateFromSidebar(Dest.SETTINGS) },
                modifier = Modifier.width(SidebarWidth),
            )
        }
        Scaffold(
            containerColor = Color.Transparent,
            modifier = Modifier.weight(1f),
            bottomBar = {
                if (showChrome) {
                    // Scoped to this lambda (its own recomposition group) on purpose: the ticking
                    // progress flow should only invalidate the mini player, not the whole screen.
                    val playerMeta by PlayerController.meta.collectAsState()
                    val chromeFadePx = with(androidx.compose.ui.platform.LocalDensity.current) { 96.dp.toPx() }
                    // Progressive: clear at the top edge, fully frosted by the nav bar — so the
                    // floating mini player (which blurs on its own) sits over a soft fade, not a slab.
                    Column(
                        modifier = Modifier
                            // Fades away as Now Playing opens and back as it closes into the mini player.
                            .graphicsLayer { alpha = 1f - PlayerSheet.expansion }
                            .then(
                                // With a sidebar there are no tabs to keep readable, and the player bar
                                // frosts itself; a frosted strip here only cut the page's glow off.
                                if (wide) Modifier
                                else if (dev.chrisbanes.haze.HazeDefaults.blurEnabled()) {
                                    Modifier.hazeEffect(state = hazeState, style = chromeStyle) {
                                        inputScale = dev.chrisbanes.haze.HazeInputScale.Auto
                                        progressive = HazeProgressive.verticalGradient(
                                            easing = androidx.compose.animation.core.FastOutSlowInEasing,
                                            startY = 0f,
                                            startIntensity = 0f,
                                            endY = chromeFadePx,
                                            endIntensity = 1f,
                                            preferPerformance = true,
                                        )
                                    }
                                } else {
                                    // No blur below Android 12L: the same clear-to-solid fade, painted plainly —
                                    // a see-through tint left song titles readable behind the tab labels.
                                    Modifier.background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, BgBase), startY = 0f, endY = chromeFadePx))
                                },
                            ),
                    ) {
                        androidx.compose.animation.AnimatedVisibility(
                            visible = playerMeta.currentSong != null,
                            enter = androidx.compose.animation.slideInVertically(initialOffsetY = { it }, animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 380f)) + fadeIn(tween(220)),
                            exit = androidx.compose.animation.slideOutVertically(targetOffsetY = { it }, animationSpec = tween(220)) + fadeOut(tween(160)),
                        ) {
                            playerMeta.currentSong?.let { song ->
                                val playbackProgress = PlayerController.progress.collectAsState()
                                MiniPlayer(
                                    song = song,
                                    isPlaying = playerMeta.isPlaying,
                                    progress = {
                                        val p = playbackProgress.value
                                        if (p.durationMs > 0) p.positionMs.toFloat() / p.durationMs else 0f
                                    },
                                    hazeState = hazeState,
                                    modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                                    onTogglePlay = { PlayerController.togglePlayPause() },
                                    onNext = { PlayerController.next() },
                                    onClick = openPlayer,
                                )
                            }
                        }
                        if (!wide) DaydreaminBottomBar(currentRoute = currentRoute, onSelect = {
                            // (Left open, Vibe would come back every time you tap Home.)
                            navController.popIfOn(Dest.VIBE)
                            navController.navigateTopLevel(it)
                        })
                    }
                }
            },
        ) { padding ->
          val openPlayer = remember(navController) {
              openPlayer
          }
          LaunchedEffect(startRoute) { if (startRoute != Dest.HOME) navController.navigate(startRoute) }
          androidx.compose.runtime.DisposableEffect(navController) {
              NavCommands.goBack = { navController.previousBackStackEntry != null && navController.popBackStack() }
              NavCommands.openSearch = { SearchFocus.requested = true; navController.navigateTopLevel(Dest.SEARCH) }
              onDispose { NavCommands.goBack = null; NavCommands.openSearch = null }
          }
          com.daydreamin.app.ui.screens.vibe.VibeOpener {
              if (navController.currentDestination?.route != Dest.VIBE && !navController.popBackStack(Dest.VIBE, inclusive = false)) {
                  navController.navigate(Dest.VIBE) {
                      launchSingleTop = true
                      // Asked for from the player (or its queue): the player makes way for it.
                      if (navController.currentDestination?.route in listOf(Dest.NOW_PLAYING, Dest.QUEUE)) popUpTo(Dest.NOW_PLAYING) { inclusive = true }
                  }
              }
          }
          // Opened from the player notification: straight to Now Playing (if something is playing and it isn't open already).
          val openRequested = com.daydreamin.app.ui.components.PlayerSheet.openRequested
          LaunchedEffect(openRequested) {
              if (!openRequested) return@LaunchedEffect
              com.daydreamin.app.ui.components.PlayerSheet.openRequested = false
              if (PlayerController.meta.value.currentSong != null && navController.currentDestination?.route != Dest.NOW_PLAYING) {
                  navController.navigate(Dest.NOW_PLAYING)
              }
          }
          androidx.compose.runtime.CompositionLocalProvider(com.daydreamin.app.ui.components.LocalOpenPlayer provides openPlayer) {
          Box(Modifier.fillMaxSize()) {
            NavHost(
                navController = navController,
                startDestination = Dest.HOME,
                modifier = Modifier
                    .drawWithContent {
                        if (PlayerSheet.backdropHeld) drawContent()
                        else { pageLayer.record { this@drawWithContent.drawContent() }; drawLayer(pageLayer) }
                    }
                    .hazeSource(hazeState),
                // Fade-through: the outgoing screen clears first, then the incoming one fades in and
                // settles from a hair smaller — two screens' text never overlaps mid-transition.
                enterTransition = { fadeThroughEnter() },
                // Opening Now Playing keeps the current screen visible beneath it for the whole flight;
                // closing it reveals that screen instantly (it was "under" the player all along).
                exitTransition = {
                    if (targetState.destination.route == Dest.NOW_PLAYING) ExitTransition.KeepUntilTransitionsFinished else fadeOut(tween(90))
                },
                popEnterTransition = {
                    // Closing a sheet (the player, Settings and the like) uncovers the page that was under it all along.
                    if (initialState.destination.route in sheetRoutes) EnterTransition.None else fadeThroughEnter()
                },
                popExitTransition = { fadeOut(tween(90)) },
            ) {
                composable(Dest.HOME) {
                  Capped(wide) {
                    HomeScreen(
                        // The sidebar already lists every place; the avatar goes to your profile.
                        onOpenDrawer = { if (wide) navController.navigateTopLevel(Dest.PROFILE) else scope.launch { drawerState.open() } },
                        onSearchClick = { SearchFocus.requested = true; navController.navigateTopLevel(Dest.SEARCH) },
                        onOpenLibrary = { tab, playlistId ->
                            LibraryLaunch.tab = tab
                            LibraryLaunch.playlistId = playlistId
                            navController.navigateTopLevel(Dest.LIBRARY)
                        },
                        contentPadding = padding,
                    )
                  }
                }
                composable(Dest.SEARCH) {
                  Capped(wide) {
                    SearchScreen(
                        contentPadding = padding,
                        onOpenPlayer = openPlayer,
                    )
                  }
                }
                composable(Dest.LIBRARY) {
                  Capped(wide) {
                    // Draws its own glow behind the status bar, like Home.
                    LibraryScreen(
                        contentPadding = padding,
                        onOpenPlayer = openPlayer,
                        onGoHome = { navController.navigateTopLevel(Dest.HOME) },
                    )
                  }
                }
                composable(Dest.PROFILE) {
                  Capped(wide) {
                    // Draws its own glow behind the status bar, like Home and Library.
                    ProfileScreen(
                        contentPadding = padding,
                        onStatistics = { navController.navigate(Dest.STATISTICS) },
                        onSettings = { navController.navigate(Dest.SETTINGS) },
                        onThemeCustomize = { navController.navigate(Dest.THEME_CUSTOMIZE) },
                        onOpenLibrary = { tab ->
                            LibraryLaunch.tab = tab
                            navController.navigateTopLevel(Dest.LIBRARY)
                        },
                        onOpenPlayer = openPlayer,
                    )
                  }
                }
                // Modal-style destinations — pushed up from the bottom over whatever's behind
                // them, like a sheet, instead of the flat tab crossfade above.
                // Now Playing choreographs its own open/close (artwork flying to and from the mini
                // player) off this transition; the navigation-level effects are only the fallback
                // for when there's no mini player to fly from/to.
                composable(
                    Dest.NOW_PLAYING,
                    enterTransition = { if (PlayerSheet.isMorphPending) EnterTransition.None else slideUpEnter() },
                    // The Queue sheet slides up *over* the player, so the player stays put beneath it.
                    exitTransition = { if (targetState.destination.route == Dest.QUEUE) ExitTransition.KeepUntilTransitionsFinished else fadeOut(tween(150)) },
                    popExitTransition = {
                        // KeepUntilTransitionsFinished (not None): stay composed while the artwork flies home.
                        if (targetState.destination.route in Dest.pagesWithPlayer && PlayerSheet.miniArtworkBounds != null) ExitTransition.KeepUntilTransitionsFinished else slideDownExit()
                    },
                    popEnterTransition = { if (initialState.destination.route == Dest.QUEUE) EnterTransition.None else fadeIn(tween(200)) },
                ) {
                    NowPlayingScreen(
                        visibility = this,
                        closingToMini = {
                            navController.currentBackStackEntry?.destination?.route in Dest.pagesWithPlayer && PlayerSheet.miniArtworkBounds != null
                        },
                        onBack = { navController.popIfOn(Dest.NOW_PLAYING) },
                        onQueueClick = { navController.navigate(Dest.QUEUE) },
                    )
                }
                // A glass sheet over Now Playing: it animates itself (slide + the room dimming) off
                // this transition, so the navigation-level effects stay out of the way.
                composable(
                    Dest.QUEUE,
                    enterTransition = { EnterTransition.None },
                    exitTransition = { fadeOut(tween(150)) },
                    popExitTransition = { ExitTransition.KeepUntilTransitionsFinished },
                    popEnterTransition = { fadeIn(tween(200)) },
                ) { QueueScreen(visibility = this, onBack = { navController.popIfOn(Dest.QUEUE) }) }
                composable(
                    Dest.SETTINGS,
                    enterTransition = { slideUpEnter() },
                    exitTransition = { fadeOut(tween(150)) },
                    popExitTransition = { slideDownExit() },
                    popEnterTransition = { fadeIn(tween(200)) },
                ) { Capped(wide, bottom = padding.calculateBottomPadding()) { SettingsScreen(onBack = { navController.popIfOn(Dest.SETTINGS) }) } }
                composable(
                    Dest.THEME_CUSTOMIZE,
                    enterTransition = { slideUpEnter() },
                    exitTransition = { fadeOut(tween(150)) },
                    popExitTransition = { slideDownExit() },
                    popEnterTransition = { fadeIn(tween(200)) },
                ) { Capped(wide, bottom = padding.calculateBottomPadding()) { ThemeCustomizeScreen(onBack = { navController.popIfOn(Dest.THEME_CUSTOMIZE) }) } }
                composable(Dest.VIBE) {
                    com.daydreamin.app.ui.screens.vibe.VibePage(contentPadding = padding, onBack = { navController.popIfOn(Dest.VIBE) }, onOpenPlayer = openPlayer)
                }
                composable(
                    Dest.STATISTICS,
                    enterTransition = { slideUpEnter() },
                    exitTransition = { fadeOut(tween(150)) },
                    popExitTransition = { slideDownExit() },
                    popEnterTransition = { fadeIn(tween(200)) },
                ) { Capped(wide, bottom = padding.calculateBottomPadding()) { StatisticsScreen(onBack = { navController.popIfOn(Dest.STATISTICS) }) } }
            }
            // Confirmations for song actions ("Added to queue"), floating just above the bottom chrome.
            ToastHost(
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = padding.calculateBottomPadding() + 12.dp),
                onOpenDownloads = {
                    LibraryLaunch.tab = com.daydreamin.app.ui.screens.library.LibraryTab.DOWNLOADS
                    navController.navigateTopLevel(Dest.LIBRARY)
                },
            )
          }
          }
        }
      }
      // Long-press song menus lift over everything, the bottom bar included.
      com.daydreamin.app.ui.components.SongContextMenuHost(hazeState)
      com.daydreamin.app.ui.screens.recap.RecapHost()
                com.daydreamin.app.ui.components.ShareHost()
      com.daydreamin.app.ui.components.ImportHost()
     }
    }
}

/**
 * A page beside the sidebar. Pages use the full width (shelves and song columns fill it, like
 * other music apps; a cap left the page's glow cut off at its edges). [bottom] keeps a page that
 * doesn't scroll under the player bar (Settings and the like) clear of it.
 */
@Composable
private fun Capped(wide: Boolean, bottom: androidx.compose.ui.unit.Dp? = null, content: @Composable () -> Unit) {
    if (!wide || bottom == null) { content(); return }
    // Settings-style pages are plain rows of text and switches: a readable width, centred.
    Box(Modifier.fillMaxSize().padding(bottom = bottom), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = 880.dp).fillMaxHeight()) { content() }
    }
}

private fun fadeThroughEnter() =
    fadeIn(tween(210, delayMillis = 90, easing = FastOutSlowInEasing)) +
        androidx.compose.animation.scaleIn(initialScale = 0.985f, animationSpec = tween(300, delayMillis = 90, easing = FastOutSlowInEasing))

private fun slideUpEnter() = slideInVertically(
    initialOffsetY = { fullHeight -> fullHeight / 3 },
    animationSpec = tween(320, easing = FastOutSlowInEasing),
) + fadeIn(tween(260))

/** Pages that open over the current one like a sheet, and close back down to it. */
private val sheetRoutes = setOf(Dest.NOW_PLAYING, Dest.SETTINGS, Dest.THEME_CUSTOMIZE, Dest.STATISTICS)

// A sheet pulled away: it sinks a little smaller as it slides down and only fades over the last part,
// so a back swipe held halfway shows it lifting off the page beneath, not two pages blended together.
private fun slideDownExit() = slideOutVertically(
    targetOffsetY = { fullHeight -> fullHeight / 3 },
    animationSpec = tween(300, easing = FastOutSlowInEasing),
) + androidx.compose.animation.scaleOut(targetScale = 0.9f, animationSpec = tween(300, easing = FastOutSlowInEasing)) +
    fadeOut(tween(160, delayMillis = 140))

/**
 * Pops [route] only if it's what's actually showing. A sheet can ask to close more than once
 * (a pull gesture ending plus its fling, say) — a bare popBackStack() would then also close
 * whatever was underneath it.
 */
private fun androidx.navigation.NavController.popIfOn(route: String) {
    if (currentBackStackEntry?.destination?.route == route) popBackStack()
}

/** Statistics, Theme and Settings from the sidebar: one copy on the stack, on top of the current tab. */
private fun androidx.navigation.NavController.navigateFromSidebar(route: String) {
    if (currentBackStackEntry?.destination?.route == route) return
    navigate(route) { launchSingleTop = true; popUpTo(route) { inclusive = true } }
}

private fun androidx.navigation.NavController.navigateTopLevel(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

