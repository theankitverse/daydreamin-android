package com.daydreamin.app.platform

import java.util.concurrent.TimeUnit

actual fun thisDevice(): ThisDevice {
    fun ask(vararg command: String): String? = runCatching {
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        if (!p.waitFor(3, TimeUnit.SECONDS)) { p.destroy(); return null }
        p.inputStream.bufferedReader().readText().trim().takeIf { p.exitValue() == 0 && it.isNotEmpty() && it.length < 80 }
    }.getOrNull()
    val os = System.getProperty("os.name").lowercase()
    val name = when {
        "mac" in os -> ask("/usr/sbin/scutil", "--get", "ComputerName")
        "win" in os -> System.getenv("COMPUTERNAME")
        else -> ask("hostname")
    }
    val kind = if ("mac" in os) "Mac" else if ("win" in os) "Windows PC" else "Linux computer"
    return ThisDevice(name ?: kind, phone = false, mark = name ?: kind)
}
