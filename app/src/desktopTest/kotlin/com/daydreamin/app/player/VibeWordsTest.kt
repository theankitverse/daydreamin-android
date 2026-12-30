package com.daydreamin.app.player

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.Region
import com.daydreamin.app.data.prefs.AppPreferences
import com.daydreamin.app.data.recommend.Recommender
import com.daydreamin.app.data.recommend.VibeMaker
import com.daydreamin.app.data.recommend.VibeMood
import com.daydreamin.app.data.taste.TasteProfile
import com.daydreamin.app.data.youtube.YouTubeExtractorService
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/** What different words turn into, to be read by a person. `DAYDREAMIN_TASTE=<a copy of an app's data folder>` turns it on; no player needed. */
class VibeWordsTest {
    @Test
    fun wordsToSongs() {
        val from = System.getenv("DAYDREAMIN_TASTE")?.let(::File) ?: return println("[vibe] skipped (set DAYDREAMIN_TASTE)")
        val dir = Files.createTempDirectory("daydreamin-words").toFile()
        listOf("taste.json", "daydreamin.preferences_pb", "home_feed.json").forEach { n -> File(from, n).takeIf { it.exists() }?.copyTo(File(dir, n)) }
        TasteProfile.init(dir)
        AppGraph.init(dir, AppPreferences(PreferenceDataStoreFactory.create { File(dir, "daydreamin.preferences_pb") }, dir), 0)
        Region.init("IN"); YouTubeExtractorService.init("IN")
        AppGraph.startHomeFeed()
        val out = StringBuilder()
        try {
            val until = System.currentTimeMillis() + 30_000
            while (AppGraph.homeFeedOrNull == null && System.currentTimeMillis() < until) Thread.sleep(50)
            val asks = listOf("chill vibes" to null, "gym punjabi" to null, "gym punjabi" to VibeMood.CALMER, "study focus beats" to null, "heartbreak" to null, "sad songs english" to null, "sad songs english" to VibeMood.LIVELIER, "Late night drive" to null)
            asks.chunked(3).forEach { some ->
                runBlocking { some.map { (words, mood) -> async { Triple(words, mood, VibeMaker.make(words, mood = mood)) } }.awaitAll() }.forEach { (words, mood, songs) ->
                    out.append("$words ${mood?.label.orEmpty()}: ${songs.size}\n   ").append(songs.take(18).joinToString(" | ") { it.title.take(24) + " ~ " + it.artist.take(16) }).append('\n')
                    assertTrue(songs.size >= 15, words)
                    assertTrue(songs.map { Recommender.titleKey(it.title) }.let { it.size == it.toSet().size }, "$words: a song twice")
                }
            }
        } finally {
            println(out)
            System.getenv("DAYDREAMIN_VIBE_REPORT")?.let { File("$it.words").writeText(out.toString()) }
            dir.deleteRecursively()
        }
    }
}
