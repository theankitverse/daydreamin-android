package com.daydreamin.app.data.recommend

import com.daydreamin.app.data.download.DownloadCheck
import com.daydreamin.app.data.download.SmartDownloads
import com.daydreamin.app.data.model.Song
import com.daydreamin.app.data.remote.ItunesSearchItem
import com.daydreamin.app.data.remote.NetworkModule
import com.daydreamin.app.data.taste.PlayStat
import com.daydreamin.app.data.youtube.YtTrack
import com.daydreamin.app.player.WeakConnection
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import kotlin.test.*

/** New releases, old downloads, smart downloads and weak connections: the choices each one makes. */
class EverydayTest {
    private fun s(id: String, artist: String = "Someone", title: String = "Song $id", video: String? = null, seconds: Int = 0) = Song(id = id, title = title, artist = artist, videoId = video, duration = seconds)
    private val now = java.time.Instant.parse("2026-12-26T00:00:00Z").toEpochMilli()
    private fun album(id: Long, name: String, by: String, date: String) = ItunesSearchItem(collectionId = id, collectionName = name, artistName = by, releaseDate = "${date}T08:00:00Z", trackCount = 1)

    @Test fun onlyRecentReleasesTheyreCreditedOn() {
        val found = listOf(
            album(1, "Tu Mil Jaaye - Single", "Sachin-Jigar, Arijit Singh & Kumaar", "2026-12-20"), album(2, "Old One", "Arijit Singh", "2025-01-01"),
            album(3, "Arijit Singh", "Somebody Else", "2026-12-20"), album(4, "Not Out Yet", "Arijit Singh", "2027-01-05"), album(6, "New Year Party Hits", "Arijit Singh & Pritam", "2026-12-23"), album(5, "Tribute", "Arijit Singh Tribute Band", "2026-12-22"),
        )
        assertEquals(listOf("Tu Mil Jaaye"), NewReleases.pick("Arijit Singh", found, now).map { it.title })
    }

    @Test fun artistsYouReallyPlay() {
        val stats = listOf(PlayStat(s("1", "Arijit Singh"), plays = 4), PlayStat(s("2", "Arijit Singh, Shreya Ghoshal"), plays = 3), PlayStat(s("3", "Once"), plays = 1), PlayStat(s("4", "Skipped"), plays = 8, skips = 7))
        assertEquals(listOf("Arijit Singh"), NewReleases.favourites(stats))
    }

    @Test fun whichDownloadsAreWrong() {
        assertFalse(DownloadCheck.isWorthChecking(s("abcdefghijk", video = "abcdefghijk")))
        val song = s("1440", "Arijit Singh", "Tum Hi Ho", video = "xxxxxxxxxxx", seconds = 262)
        assertTrue(DownloadCheck.isWorthChecking(song))
        assertFalse(DownloadCheck.isWrong(song, YtTrack("xxxxxxxxxxx", "Tum Hi Ho", "Arijit Singh - Topic", "", 262)))
        assertTrue(DownloadCheck.isWrong(song, YtTrack("xxxxxxxxxxx", "Chahun Main Ya Naa", "Arijit Singh - Topic", "", 304)))
        assertTrue(DownloadCheck.isWrong(song, YtTrack("xxxxxxxxxxx", "Tum Hi Ho (Remix)", "DJ Someone", "", 210)))
    }

    @Test fun downloadsStandInWhenTheConnectionCant() {
        val q = listOf(s("a"), s("b"), s("c"))
        assertEquals(listOf("b", "stuck", "a", "c"), WeakConnection.instead(s("stuck"), q, listOf(s("b"), s("z")))!!.map { it.playId })
        assertEquals(listOf("z", "stuck", "a", "b", "c"), WeakConnection.instead(s("stuck"), q, listOf(s("z")))!!.map { it.playId })
        assertNull(WeakConnection.instead(s("stuck"), q, emptyList()))
    }

    @Test fun smartDownloadsTakeTheMixAndLatestVibes() {
        val vibes = (1..4).map { v -> SavedVibe("v$v", "V$v", songs = (1..20).map { s("v$v-$it") }, madeAtMs = v.toLong()) }
        val chosen = SmartDownloads.choose((1..40).map { s("m$it") } + s("m1"), vibes)
        assertEquals(25 + 24, chosen.size)
        assertTrue(chosen.any { it.playId == "v4-1" } && chosen.none { it.playId == "v1-1" })
    }

    /** The store itself (DAYDREAMIN_SEARCH=1). */
    @Test fun realReleases() {
        Assume.assumeTrue(System.getenv("DAYDREAMIN_SEARCH") == "1")
        runBlocking {
            for (artist in listOf("Arijit Singh", "Taylor Swift", "Drake")) {
                val r = NewReleases.pick(artist, NetworkModule.itunes.albums(artist, country = "in").results, System.currentTimeMillis())
                println("$artist: ${r.map { it.title }}")
                r.firstOrNull()?.let { val songs = NewReleases.songs(it); println("  ${songs.map { s -> "${s.title} / ${s.artist} / ${s.duration}s" }}"); assertTrue(songs.isNotEmpty()) }
            }
        }
    }

    /** A real library's artists (DAYDREAMIN_RELEASES=<a copy of a data folder>); leaves releases.json there for a look at Home. */
    @Test fun releasesForARealLibrary() {
        val dir = System.getenv("DAYDREAMIN_RELEASES"); Assume.assumeTrue(dir != null)
        com.daydreamin.app.data.taste.TasteProfile.init(java.io.File(dir!!))
        com.daydreamin.app.AppGraph.init(java.io.File(dir), com.daydreamin.app.data.prefs.AppPreferences(androidx.datastore.preferences.core.PreferenceDataStoreFactory.create { java.io.File.createTempFile("p", ".preferences_pb").apply { delete() } }, java.io.File(dir)), 0)
        com.daydreamin.app.data.Region.init(null)
        runBlocking {
            println("artists: ${NewReleases.favourites(com.daydreamin.app.data.taste.TasteProfile.snapshot().values)}")
            NewReleases.checkIfDue()
            NewReleases.releases.value.forEach { println("${it.because} | ${it.title} | ${it.artist} | ${java.time.Instant.ofEpochMilli(it.releasedAtMs)}") }
        }
    }
}
