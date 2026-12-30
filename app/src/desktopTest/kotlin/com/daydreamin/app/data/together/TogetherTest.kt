package com.daydreamin.app.data.together

import com.daydreamin.app.data.model.Song
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import kotlin.test.*

class TogetherTest {
    private fun s(id: String, seconds: Int = 200) = Song(id = id, title = "Song $id", artist = "Someone", duration = seconds)
    private val a = s("a"); private val b = s("b")
    private val host = HostNow(a, listOf(b), positionMs = 10_000, atMs = 1_000_000, playing = true)
    private fun mine(id: String? = "a", pos: Long = 10_000, playing: Boolean = true, buffering: Boolean = false) = MineNow(id, pos, 200_000, playing, buffering)

    @Test fun inStepDoesNothing() { assertEquals(Step.Nothing, followStep(host, mine(pos = 15_600), 1_005_000)) }
    @Test fun behindJumpsAhead() { assertEquals(Step.Seek(15_000), followStep(host, mine(pos = 11_000), 1_005_000)) }
    @Test fun anotherSongLoads() { assertEquals(Step.Load(a), followStep(host, mine("z"), 1_005_000)); assertEquals(Step.Load(a), followStep(host, mine(null), 1_005_000)) }
    @Test fun loadingIsLeftAlone() { assertEquals(Step.Nothing, followStep(host, mine(pos = 0, playing = false, buffering = true), 1_005_000)) }
    @Test fun pausesAndResumesWithTheHost() {
        val paused = host.copy(playing = false)
        assertEquals(Step.Pause, followStep(paused, mine(), 1_050_000))
        assertEquals(Step.Nothing, followStep(paused, mine(playing = false), 1_050_000))
        assertEquals(Step.Play, followStep(host, mine(playing = false), 1_000_100))
    }
    @Test fun aMomentAheadAtTheChangeIsntPulledBack() {
        assertEquals(Step.Nothing, followStep(host, mine("b", pos = 500), 1_000_000 + 187_000))
        assertEquals(Step.Load(a), followStep(host, mine("b", pos = 500), 1_050_000))
    }
    @Test fun noHostSongYet() { assertEquals(Step.Nothing, followStep(HostNow(null, emptyList(), 0, 0, false), mine(), 5)) }

    @Test fun whatIsSentIsWhatIsRead() {
        val o = ListenTogether.writeNow(host) as JsonObject
        assertEquals(host, ListenTogether.readNow(o))
        // Firebase drops empty lists.
        assertEquals(emptyList(), ListenTogether.readNow(JsonObject(o - "next")).next)
    }

    @Test fun changesLandWhereTheyBelong() {
        var t: JsonElement = JsonNull
        t = t.changed("/", Json.parseToJsonElement("""{"host":"h","members":{"m1":{"name":"A"}}}"""))
        t = t.changed("/members/m2", Json.parseToJsonElement("""{"name":"B"}"""))
        t = t.changed("/now", Json.parseToJsonElement("""{"pos":5,"at":1}"""), merge = true)
        t = t.changed("/now/pos", JsonPrimitive(9))
        t = t.changed("/members/m1", JsonNull)
        assertEquals(Json.parseToJsonElement("""{"host":"h","members":{"m2":{"name":"B"}},"now":{"pos":9,"at":1}}"""), t)
        assertEquals(JsonNull, t.changed("/", JsonNull))
    }

    @Test fun followsTheEventStream() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream"); ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write("event: put\ndata: {\"path\":\"/\",\"data\":{\"host\":\"h\"}}\n\nevent: keep-alive\ndata: null\n\nevent: put\ndata: {\"path\":\"/now/pos\",\"data\":7}\n\n".toByteArray()) }
        }
        server.start()
        try {
            val seen = runBlocking { RoomApi("http://127.0.0.1:${server.address.port}") { "t" }.watch("rooms/ABC").take(2).toList() }
            assertEquals("""{"host":"h","now":{"pos":7}}""", seen.last().toString())
        } finally { server.stop(0) }
    }

    @Test fun friendsSongsPlayNextInTurn() {
        val q = ListenTogether.withRequest(listOf(a, b), s("x"), emptySet())
        assertEquals(listOf("x", "a", "b"), q.map { it.playId })
        assertEquals(listOf("x", "y", "a", "b"), ListenTogether.withRequest(q, s("y"), setOf("x")).map { it.playId })
        assertEquals(listOf("b", "a"), ListenTogether.withRequest(listOf(a, b), b, emptySet()).map { it.playId })
    }

    @Test fun codesForgiveTyping() { assertEquals("ABC234", ListenTogether.cleanCode(" abc-234 ")) }
}
