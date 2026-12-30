package com.daydreamin.app.desktop.pages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.daydreamin.app.desktop.components.ContextMenuArea
import com.daydreamin.app.desktop.components.MenuEntry
import com.daydreamin.app.desktop.components.songMenuEntries
import com.daydreamin.app.desktop.shell.DesktopUi
import com.daydreamin.app.desktop.shell.PanelTab
import com.daydreamin.app.desktop.theme.DSize
import com.daydreamin.app.ui.screens.vibe.VibePage

/** Vibe as a page of the desktop app: the phone's page, with right-click menus on its songs. */
@Composable
fun DesktopVibePage() {
    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(DSize.panelRadius))) {
        VibePage(PaddingValues(), onBack = null, onOpenPlayer = { DesktopUi.open(PanelTab.NOW_PLAYING) }) { song, play, remove, content ->
            ContextMenuArea(songMenuEntries(song, onPlay = play, extra = listOf(MenuEntry("Not for this vibe", Icons.Rounded.RemoveCircleOutline, onClick = remove)))) { content() }
        }
    }
}
