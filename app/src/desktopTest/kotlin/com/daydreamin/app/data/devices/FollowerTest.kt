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
    private inner class Player(var song: Song?, var pos: Double, var queue: List<Song>, var wants: Boolean = true, val loadMs: Long = 900, val seekMs: Long = 250, val canEase: Boolean = true, val fade: Long = 0, val startTakes: Long = 0, val showsWhereItLoaded: Boolean = false) {
        private var shown = 0L
        var now = 1_000_000L; private var ready = 0L; private var ease = 0.0; private var easeUntil = 0L; private val rnd = java.util.Random(7)
        val buffering get() = wants && now < ready
        val playing get() = wants && song != null && now >= ready && (entry == null || now < shown)
        fun cue(how: com.daydreamin.app.player.Entry) { wants = true; ready = maxOf(ready, now + seekMs); entry = how; easeUntil = 0 }
        private var entry: com.daydreamin.app.player.Entry? = null; var gaveUpOn: String? = null
        fun load(x: Song, q: List<Song>, how: com.daydreamin.app.player.Entry? = null) { song = x; pos = 0.0; queue = q; wants = true; ready = now + loadMs; entry = how }
        /** Never heard at a place it then jumps away from: what it plays is written down. */
        val heard = ArrayList<Pair<String, Long>>()
        fun seek(to: Long) { pos = to.toDouble(); ready = now + seekMs; easeUntil = 0 }
        fun next() { if (queue.isNotEmpty()) { song = queue[0]; queue = queue.drop(1); pos = 0.0; ready = now } }
        fun run(ms: Long) { repeat((ms / 10).toInt()) { if (now >= ready) entry?.let { if (showsWhereItLoaded && shown == 0L) { shown = now + 240; pos = it.atMs(0) - 4_000.0 }; if (now < shown) Unit else if (!it.plays()) { entry = null; pos = it.atMs(0).toDouble(); wants = false } else if (it.startsIn(pos.toLong()) !in -20..1_000) pos = it.atMs(200).toDouble() else if (it.startsIn(pos.toLong()) <= 0) { entry = null; ready = now + startTakes } }; if (playing) { heard += song!!.id to pos.toLong(); pos += 10 + if (now < easeUntil) ease * 10 else 0.0; if (pos >= song!!.duration * 1000 - (if (queue.isEmpty()) 0 else fade)) next() }; now += 10 } }
        fun ease(by: Long): Long? { if (!canEase || abs(by) > 500) return null; ease = if (by > 0) 0.04 else -0.04; easeUntil = now + abs(by) * 25; return abs(by) * 25 }
        fun me() = MeNow(song?.playId, pos.toLong() + rnd.nextInt(21) - 10, (song?.duration ?: 0) * 1000L, playing, wants, buffering, queue.map { it.playId }, now, fade, gaveUpOn)
        fun lead() = LeadNow(song, pos.toLong(), now, playing, wants, fade)
    }

    private inner class Pair2(val lead: Player, val mine: Player, val trim: Long = 0) {
        val f = Follower(); val did = ArrayList<Act>()
        var told = lead.lead(); var queueTold = lead.queue
        private fun entry(x: Song) = f.entry(x, { trim }, { mine.now }, { told })
        fun run(ms: Long, until: (Act) -> Boolean = { false }): Act? {
            repeat((ms / 250).toInt()) {
                // (What the lead tells takes 100 ms to arrive.)
                told = lead.lead(); queueTold = lead.queue
                lead.run(100); mine.run(100)
                var act = f.step(told, queueTold, mine.me(), trim)
                if (act is Act.Align) { did += act; act = f.aligned(mine.ease(act.byMs), told, mine.me(), trim) }
                when (act) {
                    is Act.Load -> mine.load(act.song, queueTold, entry(act.song)); Act.Next -> { mine.next(); mine.cue(entry(mine.song!!)) }; is Act.SetQueue -> mine.queue = act.songs
                    is Act.Play -> mine.cue(entry(mine.song!!)); Act.Pause -> mine.wants = false; is Act.Seek -> if (told.playing) mine.cue(entry(mine.song!!)) else mine.seek(act.toMs); else -> Unit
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
        val p = Pair2(Player(a, 60_000.0, listOf(b)), Player(null, 0.0, emptyList(), wants = false, loadMs = 2_500, seekMs = 1_400, canEase = false, startTakes = 250))
        p.noOne(60_000, "joining"); p.settled("joined", 60.0)
        // From then on it comes in on time.
        p.mine.heard.clear(); p.lead.load(z, listOf(b)); p.noOne(6_000, "their pick"); p.settled("their pick", 60.0)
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
        p.mine.gaveUpOn = "broken"; p.mine.load(c, emptyList())
        p.noOne(30_000, "not playable here")
        p.lead.next(); p.noOne(20_000, "the next one"); p.settled("back in step at the next song")
    }

    @Test fun aNapIsNotADrag() {
        val p = joined(); p.lead.run(600_000 / 10); p.mine.now += 60_000
        p.noOne(20_000, "waking up"); p.settled("after waking")
    }

    @Test fun theTrimMovesIt() { val p = Pair2(Player(a, 60_000.0, listOf(b)), Player(null, 0.0, emptyList(), false), trim = 120); p.noOne(60_000, "trimmed"); assertTrue(abs(p.apart + 120) < 40, "${p.apart}") }

    @Test fun travelsAsWritten() { val n = LeadNow(a, 1234, 99, true, true); assertEquals(n, MyDevices.read(MyDevices.write(n))); assertEquals(null, MyDevices.read(MyDevices.write(n.copy(song = null))).song) }

    /** What a guest hears is one piece of music from start to end: how many times it broke off to go on elsewhere, by more than [ms]. */
    private fun Player.breaks(ms: Long = 150) = heard.zipWithNext().count { (x, y) -> x.first == y.first && abs(y.second - x.second) > ms }

    @Test fun joiningStartsWhereTheLeadIs() {
        for (load in listOf(400L, 900L, 3_000L)) {
            val p = Pair2(Player(a, 60_000.0, listOf(b, c)), Player(null, 0.0, emptyList(), false, loadMs = load))
            p.noOne(25_000, "joining"); p.settled("joined after $load ms")
            assertTrue(p.mine.heard.first().second > 59_000, "started at ${p.mine.heard.first()}"); assertEquals(0, p.mine.breaks(), "$load: ${p.did}")
        }
    }

    @Test fun aNewSongStartsTogether() {
        // The lead takes a while to load what it picked; this one is ready first, or last.
        for ((theirs, mine) in listOf(2_500L to 500L, 900L to 900L, 500L to 2_000L)) {
            val p = Pair2(Player(a, 60_000.0, listOf(b, c), loadMs = theirs), Player(null, 0.0, emptyList(), false, loadMs = mine))
            p.noOne(25_000, "joining"); p.did.clear(); p.mine.heard.clear()
            p.lead.load(z, listOf(b)); p.noOne(20_000, "their pick"); p.settled("$theirs/$mine")
            assertEquals(0, p.mine.heard.filter { it.first == "z" }.let { h -> h.zipWithNext().count { (x, y) -> abs(y.second - x.second) > 150 } }, "$theirs/$mine: ${p.did}")
            assertTrue(p.did.count { it is Act.Load } == 1, "${p.did}")
        }
    }

    /** A computer's player says it's where it began loading, for a moment, and then jumps ahead to where the lead is by now. */
    @Test fun comingInIsntYouDragging() {
        val p = Pair2(Player(a, 60_000.0, listOf(b, c)), Player(null, 0.0, emptyList(), false, loadMs = 2_900, showsWhereItLoaded = true))
        p.noOne(25_000, "joining"); p.settled("joined")
    }

    @Test fun aSkipToASongThatIsStillLoadingThere() {
        val p = joined(); p.mine.heard.clear()
        p.lead.next(); p.lead.seek(0); p.noOne(6_000, "their skip"); p.settled("after their skip"); assertEquals(1, p.did.size, "${p.did}")
        // Slower than that: the wait isn't you pausing.
        p.lead.load(c, listOf(a)); p.noOne(8_000, "another"); p.settled("after another")
    }

    @Test fun songsCrossOverTogether() {
        for (ahead in listOf(-250, -20, 0, 20, 250)) {
            val p = Pair2(Player(a, 60_000.0, listOf(b, c), fade = 6_000), Player(null, 0.0, emptyList(), false, fade = 6_000)); p.noOne(30_000, "joining")
            p.lead.pos = 190_000.0; p.mine.pos = 190_000.0 + ahead; p.f.remeasure(); p.run(500); p.did.clear(); p.mine.heard.clear()
            p.noOne(25_000, "crossing over, $ahead ahead"); p.settled("the next song"); assertEquals(b, p.mine.song)
            assertTrue(p.did.all { it is Act.Align || it is Act.SetQueue }, "$ahead: ${p.did}"); assertEquals(0, p.mine.breaks())
        }
    }

    @Test fun aMomentsLoadingThereIsntHeardHere() {
        val l = Leader(15_000); val p = joined()
        fun news(at: Long) = l.exact(p.lead.lead()).let { n -> l.isNews(n, listOf(b), at).also { if (it) l.told(n, listOf(b), at) } }
        assertTrue(news(0)); p.lead.run(50); assertTrue(news(50), "playing, now that it is seen to move"); p.lead.run(200); assertTrue(!news(250))
        p.lead.seek(120_000); assertTrue(p.lead.buffering); assertTrue(!news(500), "stopped everyone for a blink")
        p.lead.run(300); assertTrue(!news(800)); p.lead.run(50); assertTrue(news(850), "where it is now"); p.lead.run(200); assertTrue(!news(1_050))
        p.lead.wants = false; assertTrue(news(1_100), "a pause is told at once"); p.lead.wants = true; assertTrue(news(1_200))
        // One that goes on is told: the others wait too.
        p.lead.load(z, emptyList()); assertTrue(news(1_300), "a new song is told while it still loads")
    }

    @Test fun aSongChangeIsNeverToldAsAStop() {
        val l = Leader(15_000); val p = joined().lead; val told = ArrayList<LeadNow>()
        fun look() { val n = l.exact(p.lead()); if (l.isNews(n, p.queue, p.now)) { l.told(n, p.queue, p.now); told += n }; p.run(50) }
        repeat(10) { look() }; told.clear()
        p.next(); repeat(10) { look() }
        assertEquals(b, told.first().song); assertTrue(told.all { it.playing }, "$told")
        // One that has to load first is, though: the others get it ready meanwhile.
        told.clear(); p.load(z, emptyList()); look(); assertEquals(z, told.single().song); assertEquals(false, told.single().playing)
    }

    @Test fun theRecordingTheLeadFoundIsTheOnePlayed() {
        val chart = Song(id = "chart", title = "chart", artist = "x", duration = 200)
        val p = joined(); p.lead.queue = listOf(chart); p.noOne(2_000, "queued"); p.did.clear()
        p.lead.queue = listOf(chart.copy(videoId = "found")); p.noOne(2_000, "found it")
        assertEquals("found", p.mine.queue.single().videoId)
    }

    @Test fun aClockReadThroughABadConnection() {
        val rnd = java.util.Random(3); var here = 5_000_000L; val gap = -73_421L
        val c = ServerClock { here }
        repeat(12) {
            val out = 30L + rnd.nextInt(200); val back = 20L + rnd.nextInt(if (it % 4 == 1) 3_000 else 150)
            c.read(here, here + out + back, here + out + gap); here += out + back + 1_000
        }
        assertTrue(abs(c.gapMs - gap) < 40, "off by ${c.gapMs - gap}"); assertTrue(abs(c.gapMs - gap) <= c.withinMs!! + 1)
        // The phone's clock is put right by two seconds: the old answers no longer hold.
        here += 2_000
        repeat(3) { c.read(here, here + 90, here + 45 + gap - 2_000); here += 1_000 }
        assertTrue(abs(c.gapMs - (gap - 2_000)) < 60, "off by ${c.gapMs - gap + 2_000}")
    }

    private fun joined() = Pair2(Player(a, 60_000.0, listOf(b, c)), Player(null, 0.0, emptyList(), false)).also { it.noOne(35_000, "joining"); it.settled("joined"); it.did.clear() }
}
