package com.daydreamin.app.data.together

import com.daydreamin.app.data.devices.LeadNow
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
    private val host = LeadNow(a, positionMs = 10_000, atMs = 1_000_000, playing = true, wants = true, fadeMs = 6_000)

    @Test fun whatIsSentIsWhatIsRead() {
        val o = ListenTogether.writeNow(host, listOf(b), open = true)
        assertEquals(host, ListenTogether.readNow(o))
        val loading = host.copy(playing = false, loops = true)
        assertEquals(loading, ListenTogether.readNow(ListenTogether.writeNow(loading, emptyList(), open = false)))
        assertEquals(listOf(b), ListenTogether.readQueue(JsonObject(emptyMap()), o), "no queue in the room: a host on an earlier version")
        val room = JsonObject(mapOf("queue" to JsonPrimitive(Json.encodeToString(kotlinx.serialization.builtins.ListSerializer(Song.serializer()), listOf(b, s("c"))))))
        assertEquals(listOf(b, s("c")), ListenTogether.readQueue(room, o))
    }

    /** 1.10.0 is out there: what it writes is understood here, and what's written here has all that it reads. */
    @Test fun earlierVersionsCanBeInTheRoomToo() {
        val theirs = Json.parseToJsonElement("""{"song":${JsonPrimitive(Json.encodeToString(Song.serializer(), a))},"next":[${JsonPrimitive(Json.encodeToString(Song.serializer(), b))}],"pos":10000,"at":1000000,"playing":true}""") as JsonObject
        assertEquals(host.copy(fadeMs = null), ListenTogether.readNow(theirs))
        assertEquals(false, ListenTogether.readNow(JsonObject(theirs + ("playing" to JsonPrimitive(false)))).wants)
        val mine = ListenTogether.writeNow(host, listOf(b, s("c"), s("d"), s("e")), open = true)
        for (key in listOf("song", "pos", "at", "playing")) assertTrue(key in mine, key)
        assertEquals(3, (mine["next"] as JsonArray).size, "more than it asks for would have it setting its queue over and over")
    }

    @Test fun wishesTravel() {
        for (w in listOf(ListenTogether.Wish.Play(b, 77), ListenTogether.Wish.Seek("a", 61_000, 78))) assertEquals(w, ListenTogether.Wish.read(ListenTogether.Wish.write(w)))
        // A song to add isn't one, nor is anything else.
        assertEquals(null, ListenTogether.Wish.read(Json.encodeToString(Song.serializer(), a))); assertEquals(null, ListenTogether.Wish.read("""{"do":"explode","at":1}""")); assertEquals(null, ListenTogether.Wish.read("x"))
        // The room's rules take up to 2000 characters.
        assertTrue(ListenTogether.Wish.write(ListenTogether.Wish.Play(b.copy(title = "t".repeat(150), artist = "a".repeat(150), cover = "https://lh3.googleusercontent.com/" + "c".repeat(180), coverXl = "https://lh3.googleusercontent.com/" + "c".repeat(180)), 1_767_200_000_000)).length < 2_000)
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

    @Test fun whatAGuestSendsFitsTheRoom() {
        val url = "https://lh3.googleusercontent.com/" + "x".repeat(330)
        val long = Song(id = "abcdefghijk", title = "\"Tum\" ".repeat(200), artist = "A \"B\", ".repeat(200), album = "C".repeat(900), cover = url, coverXl = url, videoId = "abcdefghijk")
        val wish = ListenTogether.Wish.Play(long, 1_767_000_000_000)
        val sent = ListenTogether.Wish.write(wish)
        assertTrue(sent.length < 2_000, "${sent.length}")
        assertEquals("abcdefghijk", (ListenTogether.Wish.read(sent) as ListenTogether.Wish.Play).song.playId)
    }

    @Test fun codesForgiveTyping() { assertEquals("ABC234", ListenTogether.cleanCode(" abc-234 ")) }
}
