package com.daydreamin.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.recommend.NewReleases
import com.daydreamin.app.data.recommend.Release
import com.daydreamin.app.player.PlayerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** What the artists you play have put out this month; tapping one plays it. */
@Composable
fun NewReleasesShelf(releases: List<Release>, contentPadding: PaddingValues, size: Dp, ink: Color = Color.White) {
    LazyRow(contentPadding = contentPadding, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items(releases, key = { it.id }) { r ->
            Column(Modifier.width(size).pressable(onClick = { play(r) })) {
                Artwork(url = r.cover, shape = RoundedCornerShape(12.dp), modifier = Modifier.size(size))
                Text(r.title, style = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
                Text("${r.because} · ${if (r.songs <= 1) "Single" else "${r.songs} songs"}", style = TextStyle(fontSize = 12.sp, color = ink.copy(alpha = 0.62f)), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun play(release: Release) {
    AppGraph.appScope.launch {
        try {
            val songs = NewReleases.songs(release)
            if (songs.isEmpty()) Toaster.show("“${release.title}” isn't out where you are yet")
            else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { PlayerController.playFromList(songs, 0) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Toaster.show("Couldn't open it. Check your connection.") }
    }
}
