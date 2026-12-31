package com.daydreamin.app.data.update

import com.daydreamin.app.platform.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "MacUpdate"

/**
 * Updating on a Mac without the disk image's window: the new app is taken out of it and laid ready
 * beside the one that's running, which it replaces once that has quit. Always in the same place, so
 * there's never a second Daydreamin.
 */
internal object MacUpdate {
    private const val BUNDLE_ID = "com.daydreamin.desktop"
    /** (Hidden, so that Spotlight and Launchpad don't list what's in it as another app.) */
    private const val STAGING = ".daydreamin-update"

    /** A new version, checked and waiting in [staged], for [target]. */
    class Ready(val staged: File, val target: File, val version: String)

    /** The app this runs from; null when it isn't an installed app (a development run). */
    fun running(): File? = bundleOf(System.getProperty("jpackage.app-path"))

    internal fun bundleOf(program: String?): File? =
        program?.let(::File)?.parentFile?.parentFile?.parentFile?.takeIf { it.name.endsWith(".app") }

    /**
     * Where the new version goes: where this one is. Opened straight from the disk image, or from
     * Downloads (which macOS runs from a hidden copy), it moves to Applications.
     */
    internal fun placeFor(running: File, applications: File = File("/Applications"), own: File = File(System.getProperty("user.home"), "Applications")): File {
        val lent = running.path.startsWith("/Volumes/") && !running.canWriteBeside() || "/AppTranslocation/" in running.path
        if (!lent) return running
        return File(if (applications.canWrite()) applications else own.apply { mkdirs() }, "Daydreamin.app")
    }

    private fun File.canWriteBeside() = parentFile?.canWrite() == true

    /** Takes the app out of [image], checks it, and lays it ready. Throws when this can't be done here. */
    fun prepare(image: File, version: String, running: File): Ready {
        val target = placeFor(running)
        if (!target.canWriteBeside()) throw IOException("${target.parent} can't be written to")
        val staging = File(target.parentFile, STAGING)
        staging.deleteRecursively()
        val mount = java.nio.file.Files.createTempDirectory("daydreamin-update").toFile()
        run("/usr/bin/hdiutil", "attach", "-quiet", "-nobrowse", "-readonly", "-noautoopen", "-mountpoint", mount.path, image.path)
        try {
            val found = File(mount, "Daydreamin.app").takeIf { it.isDirectory } ?: throw IOException("no app in the disk image")
            if (!staging.mkdirs()) throw IOException("${staging.path} can't be made")
            val staged = File(staging, "Daydreamin.app")
            run("/usr/bin/ditto", found.path, staged.path)
            check(staged, version)
            return Ready(staged, target, version)
        } catch (e: Throwable) {
            staging.deleteRecursively()
            throw e
        } finally {
            runCatching { run("/usr/bin/hdiutil", "detach", "-quiet", "-force", mount.path) }.onFailure { Log.w(TAG, "the disk image stayed open", it) }
            mount.delete()
        }
    }

    /** It's Daydreamin, the version it should be, and whole. */
    private fun check(app: File, version: String) {
        fun info(key: String) = run("/usr/bin/plutil", "-extract", key, "raw", "-o", "-", File(app, "Contents/Info.plist").path).trim()
        if (info("CFBundleIdentifier") != BUNDLE_ID) throw IOException("the disk image holds another app")
        if (info("CFBundleShortVersionString") != version) throw IOException("the disk image holds another version")
        run("/usr/bin/codesign", "--verify", "--deep", "--strict", app.path)
    }

    /**
     * Puts [ready] in place once the program [pid] has quit, then opens it if [reopen]. A small script
     * does it, as this app can't be running meanwhile. If the new one can't be put there, the old one goes back.
     */
    fun replaceAfter(pid: Long, ready: Ready, reopen: Boolean, args: List<String> = emptyList(), opener: String = "/usr/bin/open"): Process =
        ProcessBuilder(listOf("/bin/sh", "-c", SWAP, "daydreamin-update", "$pid", ready.staged.path, ready.target.path, if (reopen) opener else "") + args)
            .directory(File("/")).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()

    private val SWAP = """
        pid="${'$'}1"; new="${'$'}2"; app="${'$'}3"; opener="${'$'}4"; shift 4
        trap '' HUP
        n=0
        while kill -0 "${'$'}pid" 2>/dev/null; do n=${'$'}((n+1)); [ ${'$'}n -gt 300 ] && exit 1; sleep 0.2; done
        old="${'$'}(dirname "${'$'}new")/previous.app"
        if [ -e "${'$'}app" ]; then mv "${'$'}app" "${'$'}old" || { [ -n "${'$'}opener" ] && "${'$'}opener" "${'$'}app"; exit 1; }; fi
        if mv "${'$'}new" "${'$'}app"; then done=0; else done=1; [ -e "${'$'}old" ] && mv "${'$'}old" "${'$'}app"; fi
        [ -e "${'$'}app" ] && rm -rf "${'$'}(dirname "${'$'}new")"
        if [ -n "${'$'}opener" ]; then if [ ${'$'}# -gt 0 ]; then "${'$'}opener" "${'$'}app" --args "${'$'}@"; else "${'$'}opener" "${'$'}app"; fi; fi
        exit ${'$'}done
    """.trimIndent()

    /** At start: closes the installer's disk image, if it was left open, and clears away an update that never finished. */
    fun tidyUp(running: File) {
        File(running.parentFile, STAGING).takeIf { it.isDirectory }?.deleteRecursively()
        if (running.path.startsWith("/Volumes/")) return
        runCatching { installersOpen(run("/usr/bin/hdiutil", "info")).forEach { run("/usr/bin/hdiutil", "detach", "-quiet", it) } }
            .onFailure { Log.d(TAG, "an installer stayed open: ${it.message}") }
    }

    /** Where Daydreamin's own disk images are mounted, from what `hdiutil info` lists. */
    internal fun installersOpen(info: String): List<String> = info.split(Regex("(?m)^=+$")).flatMap { image ->
        val file = Regex("(?m)^image-path\\s*:\\s*(.+)$").find(image)?.groupValues?.get(1)?.trim()?.substringAfterLast('/') ?: return@flatMap emptyList()
        if (!Regex("Daydreamin[-.].*dmg").matches(file)) emptyList()
        else Regex("(?m)^/dev/\\S+\\s.*?(/Volumes/Daydreamin.*)$").findAll(image).map { it.groupValues[1].trim() }.toList()
    }

    private fun run(vararg command: String): String {
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        p.outputStream.close()
        val said = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(120, TimeUnit.SECONDS)) { p.destroyForcibly(); throw IOException("${command[0].substringAfterLast('/')} took too long") }
        if (p.exitValue() != 0) throw IOException("${command[0].substringAfterLast('/')} failed: ${said.trim().take(200)}")
        return said
    }
}
