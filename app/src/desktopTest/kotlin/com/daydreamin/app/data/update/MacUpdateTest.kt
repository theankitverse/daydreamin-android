package com.daydreamin.app.data.update

import org.junit.Assume
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MacUpdateTest {
    private val dir = java.nio.file.Files.createTempDirectory("mac update").toFile()
    // (It's only ever used on a Mac, and paths are written another way on Windows.)
    @BeforeTest fun onlyOnAMac() = Assume.assumeTrue("mac" in System.getProperty("os.name").lowercase())
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private fun app(at: File, version: String) = at.apply { mkdirs(); File(this, "version").writeText(version) }
    private fun version(at: File) = File(at, "version").readText()

    @Test fun findsTheAppItRunsFrom() {
        assertEquals(File("/Applications/Daydreamin.app"), MacUpdate.bundleOf("/Applications/Daydreamin.app/Contents/MacOS/Daydreamin"))
        assertEquals(null, MacUpdate.bundleOf("/usr/bin/java")); assertEquals(null, MacUpdate.bundleOf(null))
    }

    @Test fun updatesWhereItIsAndMovesInWhenItIsOnlyLent() {
        val apps = File(dir, "Applications").apply { mkdirs() }
        val here = File(dir, "Music/Daydreamin.app")
        assertEquals(here, MacUpdate.placeFor(here, apps))
        assertEquals(File(apps, "Daydreamin.app"), MacUpdate.placeFor(File("/Volumes/Daydreamin 7/Daydreamin.app"), apps))
        assertEquals(File(apps, "Daydreamin.app"), MacUpdate.placeFor(File("/private/var/folders/x/AppTranslocation/1/d/Daydreamin.app"), apps))
        // Someone who may not change Applications has one of their own.
        val own = File(dir, "home/Applications")
        assertEquals(File(own, "Daydreamin.app"), MacUpdate.placeFor(File("/Volumes/Daydreamin 7/Daydreamin.app"), File(dir, "not there"), own))
    }

    private fun swap(staged: File, target: File, reopen: Boolean): Pair<Int, String> {
        val running = ProcessBuilder("sleep", "1").start()
        val opened = File(dir, "opened"); val opener = File(dir, "opener").apply { writeText("#!/bin/sh\necho \"\$@\" > '${opened.path}'\n"); setExecutable(true) }
        val p = MacUpdate.replaceAfter(running.pid(), MacUpdate.Ready(staged, target, "2"), reopen, if (reopen) listOf("--data-dir", "a b") else emptyList(), opener.path)
        Thread.sleep(300)
        if (target.exists()) assertEquals("1", version(target), "nothing moves while the app runs")
        assertTrue(p.waitFor(20, TimeUnit.SECONDS))
        return p.exitValue() to (if (opened.exists()) opened.readText().trim() else "")
    }

    @Test fun theNewOneTakesTheOldOnesPlace() {
        val target = app(File(dir, "Applications/Daydreamin.app"), "1"); File(target, "gone in 2").writeText("")
        val staged = app(File(dir, "Applications/.daydreamin-update/Daydreamin.app"), "2")
        val (code, opened) = swap(staged, target, reopen = true)
        assertEquals(0, code); assertEquals("2", version(target)); assertFalse(File(target, "gone in 2").exists())
        assertEquals(listOf("Daydreamin.app"), File(dir, "Applications").list()!!.toList(), "one app, and nothing left behind")
        assertEquals("${target.path} --args --data-dir a b", opened)
    }

    @Test fun quittingInstallsItWithoutOpeningIt() {
        val target = app(File(dir, "Applications/Daydreamin.app"), "1")
        val (code, opened) = swap(app(File(dir, "Applications/.daydreamin-update/Daydreamin.app"), "2"), target, reopen = false)
        assertEquals(0, code); assertEquals("2", version(target)); assertEquals("", opened)
    }

    @Test fun theOldOneComesBackIfTheNewOneIsGone() {
        val target = app(File(dir, "Applications/Daydreamin.app"), "1")
        val staged = File(dir, "Applications/.daydreamin-update/Daydreamin.app").apply { parentFile.mkdirs() }
        val (code, opened) = swap(staged, target, reopen = true)
        assertEquals(1, code); assertEquals("1", version(target)); assertTrue(opened.startsWith(target.path))
        assertEquals(listOf("Daydreamin.app"), File(dir, "Applications").list()!!.toList())
    }

    @Test fun findsOnlyItsOwnInstallersLeftOpen() {
        val info = """
            framework       : 700
            driver          : 27
            ================================================
            image-path      : /Users/me/Downloads/Daydreamin-1.6.0-macos-arm64.dmg
            image-type      : UDIF read-only compressed (zlib)
            /dev/disk8	GUID_partition_scheme	
            /dev/disk8s1	48465300-0000-11AA-AA11-00306543ECAC	/Volumes/Daydreamin 1
            ================================================
            image-path      : /Users/me/Backups/music.dmg
            /dev/disk9s1	48465300-0000-11AA-AA11-00306543ECAC	/Volumes/Daydreamin songs
        """.trimIndent()
        assertEquals(listOf("/Volumes/Daydreamin 1"), MacUpdate.installersOpen(info))
        assertEquals(emptyList(), MacUpdate.installersOpen("framework : 700"))
    }
}
