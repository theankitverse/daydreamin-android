package com.daydreamin.app.data.repository

import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.recommend.Recommender
import com.daydreamin.app.data.recommend.VibeBlend
import com.daydreamin.app.data.recommend.VibeMaker
import com.daydreamin.app.data.update.ReleaseFallback
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import com.daydreamin.app.data.youtube.YtTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SearchRankingTest {
    private var n = 0
    private fun yt(title: String, artist: String, views: Long = -1, seconds: Int = 200) = YtTrack("v${n++}", title, artist, "", seconds, views)
    private fun it(title: String, artist: String, album: String = "Single") = Song(id = "i${n++}", title = title, artist = artist, album = album, cover = "art", coverXl = "artXl")

    @Test fun `the one the world listens to beats a namesake`() {
        val r = SearchRanking.rank("starboy", listOf(yt("Starboy", "Nobody"), yt("Starboy (feat. Daft Punk)", "The Weeknd")), emptyList(), listOf(yt("The Weeknd - Starboy ft. Daft Punk (Official Video)", "TheWeekndVEVO", 2_500_000_000)))
        assertEquals("The Weeknd", r.first().artist)
    }

    @Test fun `typos and other spellings find the song`() {
        val songs = listOf(yt("Beliver", "Nobody"), yt("Believer", "Imagine Dragons"))
        assertEquals("Imagine Dragons", SearchRanking.rank("beliver", songs, emptyList(), listOf(yt("Imagine Dragons - Believer (Official Music Video)", "ImagineDragonsVEVO", 2_700_000_000))).first().artist)
        assertEquals("Kesariya", SearchRanking.rank("kesarya", listOf(yt("Something Else", "X"), yt("Kesariya", "Arijit Singh")), emptyList(), emptyList()).first().title)
    }

    @Test fun `what was typed beats what YouTube thinks was meant`() {
        val r = SearchRanking.rank(
            "nanchaku", listOf(yt("Nanchaku", "Seedhe Maut"), yt("Chapatsu Hakusho", "Nunchaku"), yt("Shita Uchi", "Nunchaku"), yt("Sports", "Nunchaku"), yt("Nunchaku", "Rey")),
            emptyList(), listOf(yt("Seedhe Maut - 'Nanchaku' ft MC STAN | Azadi Records", "Seedhe Maut", 43_000_000)), corrected = "nunchaku",
        )
        assertEquals("Seedhe Maut", r.first().artist)
    }

    @Test fun `only the same song stands in for a song`() {
        fun fits(title: String, channel: String, s: Int) = SearchRanking.standsInFor("Nanchaku", "Seedhe Maut", 194, yt(title, channel, seconds = s)) > 0
        assertTrue(fits("Seedhe Maut - 'Nanchaku' ft MC STΔN | Azadi Records", "Seedhe Maut", 198))
        assertTrue(fits("Seedhe Maut - 'Nanchaku' ft MC STΔN LYRICS", "MyLyrics", 194))
        listOf(Triple("NAMUNA", "Seedhe Maut", 108), Triple("KODAK", "King", 363), Triple("Seedhe Maut 'Nanchaku' Reaction", "AFAIK", 200), Triple("Seedhe Maut - 'Nanchaku' LIVE", "Exclusive", 200),
            Triple("Seedhe Maut - Nanchaku (Behind The Scenes)", "Azadi Records", 190), Triple("Nanchaku", "JAZZY NANU", 128), Triple("Nunchaku", "Rey", 190), Triple("Seedhe Maut Nanchaku", "X", 61))
            .forEach { (a, b, c) -> assertTrue(!fits(a, b, c), "$a by $b") }
        assertTrue(SearchRanking.standsInFor("Kesariya (From \"Brahmastra\")", "Pritam, Arijit Singh & Amitabh Bhattacharya", 268, yt("Kesariya - Brahmāstra | Ranbir Kapoor | Pritam | Arijit Singh", "Sony Music India", seconds = 290)) > 0)
    }

    @Test fun `a sequel isn't the song`() {
        fun fits(want: String, found: String, s: Int) = SearchRanking.standsInFor(want, "Miss Pooja & Millind Gaba", 266, yt(found, "Speed Records", seconds = s)) > 0
        assertTrue(!fits("Sohnea", "Miss Pooja Ft Millind Gaba | Sohnea 2 (Official Video)", 266))
        assertTrue(!fits("Sohnea 2", "Miss Pooja Ft Millind Gaba | Sohnea (Official Video)", 266))
        assertTrue(fits("Sohnea 2", "Sohnea 2 (HD Video) | Miss Pooja ft Millind Gaba", 270))
        assertTrue(fits("Sohnea (feat. Millind Gaba)", "Sohnea - Miss Pooja Ft Millind Gaba 2013", 268))
        assertTrue(!SearchRanking.sameSong("Sohnea", "Miss Pooja", "Sohnea 2", "Miss Pooja"))
        assertEquals(2, SearchRanking.rank("kesariya", listOf(yt("Kesariya", "Arijit Singh"), yt("Kesariya 2", "Arijit Singh")), emptyList(), emptyList()).size)
    }

    @Test fun `a song only YouTube has is found too`() {
        val r = SearchRanking.rank("pahadi mashup dj ravi", listOf(yt("Pahadi", "Other")), emptyList(), listOf(yt("Pahadi Mashup | DJ Ravi", "DJ Ravi", 800_000)))
        assertEquals("DJ Ravi", r.first().artist)
    }

    @Test fun `asked for lofi, get lofi, and otherwise not`() {
        val songs = listOf(yt("Tum Hi Ho", "Arijit Singh"), yt("Tum Hi Ho (Lofi)", "Arijit Singh"))
        assertTrue("Lofi" in SearchRanking.rank("tum hi ho lo-fi", songs, emptyList(), emptyList()).first().title)
        assertEquals("Tum Hi Ho", SearchRanking.rank("tum hi ho", songs.reversed(), emptyList(), emptyList()).first().title)
    }

    @Test fun `an artist's name gives their songs`() {
        val music = List(8) { yt("Song $it", "Karan Aujla") } + yt("Karan Aujla", "Somebody")
        val r = SearchRanking.rank("karan aujla", music, emptyList(), emptyList())
        assertTrue(r.take(8).all { it.artist == "Karan Aujla" })
    }

    @Test fun `both catalogs' entries become one, with YouTube's audio and iTunes' artwork`() {
        val r = SearchRanking.rank("zaalima", listOf(yt("Zaalima", "Arijit Singh & Harshdeep Kaur")), listOf(it("Zaalima (From \"Raees\")", "Arijit Singh", "Raees")), emptyList())
        assertEquals(1, r.size)
        assertEquals("artXl", r[0].coverXl); assertEquals("Raees", r[0].album); assertTrue(r[0].videoId != null)
    }

    @Test fun `a title in another script isn't lost`() {
        assertEquals("तुमहीहो", YouTubeExtractorService.normalizeTitleForDedup("तुम ही हो (Official Video)"))
        assertTrue(SearchRanking.rank("तुम ही हो", listOf(yt("Tum Hi Ho", "Arijit Singh")), emptyList(), emptyList()).isNotEmpty())
        assertTrue(SearchRanking.rank("!!!", listOf(yt("Tum Hi Ho", "Arijit Singh")), emptyList(), emptyList()).size <= 1)
    }

    @Test fun `titles lose their clutter and keep their name`() {
        assertEquals("Sheila Ki Jawani", cleanVideoTitle("\"Sheila Ki Jawani\" Full Song"))
        assertEquals("Le Le Mazaa Le", cleanVideoTitle("Le Le Mazaa Le Song Lyrics"))
        assertEquals("Video Games", cleanVideoTitle("Video Games"))
        assertEquals("Lyrics", cleanVideoTitle("Lyrics"))
        assertEquals("Bohemian Rhapsody" to "Queen", yt("Queen – Bohemian Rhapsody (Official Video)", "Queen Official").toSong().let { it.title to it.artist })
    }

    @Test fun `one of each song, however it was uploaded`() {
        val songs = listOf(it("Kalyani", "ARJN"), it("KALYANI ARJN", "Money Verse and ARJN"), it("Dooron Dooron", "Paresh Pahuja"), it("Dooron Dooron - Paresh Pahuja", "Paresh Pahuja"), it("Hello", "Adele"), it("Hello Hello", "Someone"))
        assertEquals(listOf("Kalyani", "Dooron Dooron", "Hello", "Hello Hello"), Recommender.distinctSongs(songs).map { it.title })
    }

    @Test fun `a vibe is what its playlists agree on`() {
        val agreed = yt("Everyone's Pick", "A")
        val lists = List(4) { l -> List(15) { yt("Only $l $it", "Artist $l$it") } + agreed.copy(videoId = "x$l") }
        val songs = VibeMaker.compose(lists, emptyMap(), emptySet(), emptySet(), emptySet(), VibeBlend.BALANCED, 20)
        assertEquals("Everyone's Pick", songs.first().title)
        assertEquals(20, songs.size)
        val fresh = VibeMaker.compose(lists, emptyMap(), setOf(Recommender.titleKey("Everyone's Pick")), emptySet(), emptySet(), VibeBlend.FRESH, 20)
        assertTrue(fresh.none { it.title == "Everyone's Pick" })
    }

    @Test fun `the updater finds a file through GitHub's other door, and nobody else's`() {
        val listing = """{"assets":[{"name":"a.dmg","url":"https://api.github.com/repos/o/r/releases/assets/1"},{"name":"b.dmg","url":"https://evil.example/1"}]}"""
        assertEquals("https://api.github.com/repos/o/r/releases/assets/1", ReleaseFallback.assetUrl(listing, "a.dmg"))
        assertEquals(null, ReleaseFallback.assetUrl(listing, "b.dmg"))
        assertNotEquals("x", ReleaseFallback.assetUrl(listing, "c.dmg"))
    }
}
