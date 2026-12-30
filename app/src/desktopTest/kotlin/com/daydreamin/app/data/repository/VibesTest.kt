package com.daydreamin.app.data.repository

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.recommend.SavedVibe
import com.daydreamin.app.data.recommend.VibeMaker
import com.daydreamin.app.data.recommend.Vibes
import com.daydreamin.app.data.recommend.VibesState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VibesTest {
    private fun songs(prefix: String, n: Int) = (1..n).map { Song(id = "$prefix$it", title = "$prefix $it", artist = "Artist $it") }
    private val rain = SavedVibe("w:rain", "Rain", "rain", songs = songs("r", 10))
    private val gym = SavedVibe("w:gym", "Gym", "gym", songs = songs("g", 10))
    private val other = songs("x", 10)

    @Test fun `a vibe is on from however it was started until something else is played`() {
        val none = VibesState(listOf(rain, gym))
        fun on(s: VibesState, song: Song, queue: List<Song>) = Vibes.playingAfter(s, song, queue)
        assertEquals("w:rain", on(none, rain.songs[0], rain.songs.drop(1)), "a saved copy played from the library")
        assertEquals(null, on(none, rain.songs[0], emptyList()), "one of its songs, on its own")
        assertEquals(null, on(none, other[0], other.drop(1)))
        val raining = none.copy(playingId = "w:rain")
        assertEquals("w:rain", on(raining, rain.songs.last(), emptyList()), "its last song")
        assertEquals("w:rain", on(raining, other[0], rain.songs.drop(5)), "a song queued by hand in the middle")
        assertEquals(null, on(raining, other[0], other.drop(1)), "another list")
        assertEquals("w:gym", on(raining, gym.songs[0], gym.songs.drop(1)), "another vibe")
    }

    @Test fun `moods are told apart from songs`() {
        listOf("rainy night drive", "gym punjabi", "90s bollywood romance", "sad songs", "road trip").forEach { assertTrue(VibeMaker.soundsLikeVibe(it), it) }
        listOf("nanchaku", "tum hi ho", "bohemian rhapsody", "arijit singh", "seedhe maut", "chill").forEach { assertFalse(VibeMaker.soundsLikeVibe(it), it) }
    }

    @Test fun `vibes survive being saved`() {
        val state = VibesState(listOf(rain.copy(from = other[0], unwanted = setOf("a"))), "w:rain")
        assertEquals(state, Json.decodeFromString<VibesState>(Json.encodeToString(state)))
    }
}
