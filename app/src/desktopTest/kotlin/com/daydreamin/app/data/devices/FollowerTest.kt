package com.daydreamin.app.data.devices

import com.daydreamin.app.data.model.Song
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FollowerTest {
    private fun s(id: String, secs: Int = 200) = Song(id = id, title = id, artist = "x", duration = secs, videoId = id)
    private val a = s("a"); private val b = s("b"); private val c = s("c"); private val z = s("z")

    /** A player on simulated time: loads and seeks take a while, positions are read with some jitter, and what's queued follows by itself. */
    private inner class Player(var song: Song?, var pos: Double, var queue: List<Song>, var wants: Boolean = true, val loadMs: Long = 900, val seekMs: Long = 250, val canEase: Boolean = true) {
        var now = 1_000_000L; private var ready = 0L; private var ease = 0.0; private var easeUntil = 0L; private val rnd = java.util.Random(7)
        val buffering get() = wants && now < ready
        val playing get() = wants && song != null && now >= ready
        fun load(x: Song, q: List<Song>) { song = x; pos = 0.0; queue = q; wants = true; ready = now + loadMs }
        fun seek(to: Long) { pos = to.toDouble(); ready = now + seekMs; easeUntil = 0 }
        fun next() { if (queue.isNotEmpty()) { song = queue[0]; queue = queue.drop(1); pos = 0.0; ready = now } }
        fun run(ms: Long) { repeat((ms / 10).toInt()) { if (playing) { pos += 10 + if (now < easeUntil) ease * 10 else 0.0; if (pos >= song!!.duration * 1000) next() }; now += 10 } }
        fun ease(by: Long): Long? { if (!canEase || abs(by) > 500) return null; ease = if (by > 0) 0.04 else -0.04; easeUntil = now + abs(by) * 25; return abs(by) * 25 }
        fun me() = MeNow(song?.playId, pos.toLong() + rnd.nextInt(21) - 10, (song?.duration ?: 0) * 1000L, playing, wants, buffering, queue.map { it.playId }, now)
        fun lead() = LeadNow(song, pos.toLong(), now, playing, wants)
    }

    private inner class Pair2(val lead: Player, val mine: Player, val trim: Long = 0) {
        val f = Follower(); val did = ArrayList<Act>()
        var told = lead.lead(); var queueTold = lead.queue
        fun run(ms: Long, until: (Act) -> Boolean = { false }): Act? {
            repeat((ms / 250).toInt()) {
                // (What the lead tells takes 100 ms to arrive.)
                told = lead.lead(); queueTold = lead.queue
                lead.run(100); mine.run(100)
                var act = f.step(told, queueTold, mine.me(), trim)
                if (act is Act.Align) { did += act; act = f.aligned(mine.ease(act.byMs), told, mine.me(), trim) }
                when (act) {
                    is Act.Load -> mine.load(act.song, queueTold); Act.Next -> mine.next(); is Act.SetQueue -> mine.queue = act.songs
                    Act.Play -> mine.wants = true; Act.Pause -> mine.wants = false; is Act.Seek -> mine.seek(act.toMs); else -> Unit
                }
                if (act != Act.Nothing) did += act
                if (act is Act.TakeOver || until(act)) return act
                lead.run(150); mine.run(150)
            }
            return null
        }
        val apart get() = lead.pos - mine.pos
        fun settled(what: String, limit: Double = 40.0) { assertEquals(lead.song, mine.song, "$what: $did"); assertTrue(abs(apart) < limit, "$what: ${apart}ms apart, $did") }
        fun noOne(ms: Long, what: String) = assertEquals(null, run(ms), "$what: taken for you doing something. $did")
    }

    @Test fun joinsMidSongAndGetsClose() {
        for (ease in listOf(true, false)) {
            val p = Pair2(Player(a, 60_000.0, listOf(b, c)), Player(z, 5_000.0, listOf(c)).apply { wants = true })
            p.noOne(35_000, "joining"); p.settled("joined, easing=$ease"); assertEquals(listOf(b, c), p.mine.queue)
            // And then leaves well alone.
            p.did.clear(); p.noOne(60_000, "playing on"); assertTrue(p.did.size <= 2, "${p.did}"); p.settled("a minute later")
        }
    }

    @Test fun aSlowSeekerLearnsHowSlow() {
        val p = Pair2(Player(a, 60_000.0, listOf(b)), Player(null, 0.0, emptyList(), wants = false, loadMs = 2_500, seekMs = 1_400, canEase = false))
        p.noOne(60_000, "joining"); p.settled("joined", 60.0)
        assertTrue(p.did.count { it is Act.Seek } <= 5, "${p.did}")
    }

    @Test fun pausesAndPlaysWithTheLead() {
        val p = joined()
        p.lead.wants = false; p.noOne(3_000, "their pause"); assertEquals(false, p.mine.wants); assertTrue(abs(p.apart) < 450)
        p.lead.wants = true; p.noOne(20_000, "their play"); p.settled("playing again")
        p.lead.seek(150_000); p.noOne(20_000, "their seek"); p.settled("after their seek")
        p.lead.next(); p.noOne(20_000, "their skip"); p.settled("after their skip"); assertEquals(b, p.mine.song)
        p.lead.load(z, listOf(a)); p.noOne(25_000, "their pick"); p.settled("after their pick"); assertEquals(listOf(a), p.mine.queue)
        p.lead.queue = listOf(c, b); p.noOne(2_000, "their queue"); assertEquals(listOf(c, b), p.mine.queue)
    }

    @Test fun songsFollowOnTheirOwn() {
        for (ahead in listOf(-1_000, 0, 1_000)) {
            val p = joined(); p.lead.pos = 190_000.0; p.mine.pos = 190_000.0 + ahead
            p.f.remeasure(); p.run(500); p.did.clear()
            p.noOne(35_000, "a song ending, $ahead ms ahead"); p.settled("the next song"); assertEquals(b, p.mine.song)
            assertTrue(p.did.none { it is Act.Load }, "loaded what was already lined up: ${p.did}")
        }
    }

    @Test fun aRepeatedSongIsFollowedBack() {
        val p = joined(); p.lead.pos = 198_000.0; p.mine.pos = 198_000.0
        p.run(250); p.did.clear()
        repeat(12) { p.lead.run(0); if (p.lead.song == b) p.lead.load(a, listOf(b, c)); p.noOne(500, "repeating") }
        p.noOne(30_000, "repeating"); p.settled("the same song again"); assertEquals(a, p.mine.song)
    }

    @Test fun whatYouDoHereTakesTheLead() {
        fun after(what: String, you: Player.() -> Unit): Act? { val p = joined(); p.mine.you(); return p.run(2_000).also { assertTrue(it is Act.TakeOver, "$what: ${p.did}") } }
        after("pause") { wants = false }
        after("skip") { next() }
        after("another song") { load(z, listOf(c)) }
        after("drag ahead") { seek(150_000) }
        after("drag back") { seek(10_000) }
        after("queue") { queue = queue + z }
        val p = joined(); p.lead.wants = false; p.noOne(4_000, "their pause"); p.mine.wants = true; assertTrue(p.run(2_000) is Act.TakeOver, "play")
    }

    @Test fun switchedOnWhileTheLeadIsPausedItStaysQuiet() {
        for (playing in listOf(true, false)) {
            val p = Pair2(Player(a, 60_000.0, listOf(b, c), wants = false), Player(z, 5_000.0, listOf(c), wants = playing))
            p.noOne(10_000, "paused there"); assertEquals(false, p.mine.wants); assertTrue(p.did.none { it is Act.Load }, "${p.did}")
            p.lead.wants = true; p.noOne(35_000, "their play"); p.settled("playing now")
            // And your own play here, before the lead has played anything, counts as yours.
            val q = Pair2(Player(a, 60_000.0, listOf(b), wants = false), Player(z, 5_000.0, listOf(c), wants = playing))
            q.noOne(5_000, "paused there"); q.mine.wants = true; assertTrue(q.run(2_000) is Act.TakeOver, "${q.did}")
        }
    }

    @Test fun aSongThatWontPlayHereDoesntSkipItForTheRest() {
        val p = joined(); val broken = s("broken")
        p.lead.load(broken, listOf(c))
        assertTrue(p.run(3_000) { it is Act.Load } is Act.Load)
        // It gives up on it and moves on, as players do.
        p.mine.load(c, emptyList())
        p.noOne(30_000, "not playable here")
        p.lead.next(); p.noOne(20_000, "the next one"); p.settled("back in step at the next song")
    }

    @Test fun aNapIsNotADrag() {
        val p = joined(); p.lead.run(600_000 / 10); p.mine.now += 60_000
        p.noOne(20_000, "waking up"); p.settled("after waking")
    }

    @Test fun theTrimMovesIt() { val p = Pair2(Player(a, 60_000.0, listOf(b)), Player(null, 0.0, emptyList(), false), trim = 120); p.noOne(60_000, "trimmed"); assertTrue(abs(p.apart + 120) < 40, "${p.apart}") }

    @Test fun travelsAsWritten() { val n = LeadNow(a, 1234, 99, true, true); assertEquals(n, MyDevices.read(MyDevices.write(n))); assertEquals(null, MyDevices.read(MyDevices.write(n.copy(song = null))).song) }

    private fun joined() = Pair2(Player(a, 60_000.0, listOf(b, c)), Player(null, 0.0, emptyList(), false)).also { it.noOne(35_000, "joining"); it.settled("joined"); it.did.clear() }
}
