package com.daydreamin.app.data.devices

import com.daydreamin.app.platform.steadyMillis

/**
 * The server's clock, as read from its answers, so that several devices mean the same moment.
 *
 * An answer stamped [read]'s `server` was stamped somewhere between asking and hearing back, which
 * bounds how far apart the two clocks are; several answers together narrow it down. One slow answer
 * can't mislead it: it only says less than the quick ones do.
 */
class ServerClock(private val here: () -> Long = ::steadyMillis) {
    private class Bounds(val low: Long, val high: Long)
    private val answers = ArrayDeque<Bounds>()

    /** The server's clock minus this device's. */
    @Volatile var gapMs = 0L
        private set
    /** How far off [gapMs] can be; null before the first answer. */
    @Volatile var withinMs: Long? = null
        private set

    fun now(): Long = here() + gapMs

    @Synchronized fun read(asked: Long, heard: Long, server: Long) {
        if (heard < asked) return // (this device's clock was changed meanwhile)
        if (answers.size == KEEP) answers.removeFirst()
        answers.addLast(Bounds(server - heard, server - asked))
        // Answers that can't all be true: this device's clock was moved since the older ones.
        while (answers.size > 1 && answers.maxOf { it.low } > answers.minOf { it.high } + SLACK_MS) answers.removeFirst()
        val low = answers.maxOf { it.low }; val high = answers.minOf { it.high }
        gapMs = (low + high) / 2
        withinMs = ((high - low) / 2).coerceAtLeast(0)
    }

    private companion object {
        const val KEEP = 20
        /** Clocks drift a little, and stamps are in whole milliseconds. */
        const val SLACK_MS = 10L
    }
}
