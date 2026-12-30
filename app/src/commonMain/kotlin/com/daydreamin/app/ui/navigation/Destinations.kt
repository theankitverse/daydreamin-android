package com.daydreamin.app.ui.navigation

object Dest {
    const val HOME = "home"
    const val SEARCH = "search"
    const val LIBRARY = "library"
    const val PROFILE = "profile"
    const val NOW_PLAYING = "now_playing"
    const val QUEUE = "queue"
    const val SETTINGS = "settings"
    const val THEME_CUSTOMIZE = "theme_customize"
    const val STATISTICS = "statistics"
    const val VIBE = "vibe"

    val bottomNavRoutes = listOf(HOME, SEARCH, LIBRARY, PROFILE)
    /** Pages with the mini player and tabs under them; Now Playing grows out of the mini player and closes back into it on these. */
    val pagesWithPlayer = bottomNavRoutes + VIBE
}
