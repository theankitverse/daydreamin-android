package com.daydreamin.app.player

import com.daydreamin.app.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals

class GoingRoundTest {
    private fun s(id: String) = Song(id = id)
    private fun List<Song>.ids() = joinToString("") { it.id }
    private val list = "abcd".map { s(it.toString()) }

    @Test fun theListComesRoundAgain() {
        val g = GoingRound(); var now = list[0]; var queue = list.drop(1); val played = StringBuilder(now.id)
        repeat(9) { val was = now; now = queue.first(); queue = g.left(was, queue.drop(1), repeatAll = true); played.append(now.id) }
        assertEquals("abcdabcdab", played.toString()); assertEquals("cda", queue.ids())
    }

    @Test fun turnedOnHalfwayItGetsTheWholeListAndOffGivesItBack() {
        val g = GoingRound()
        var queue = g.left(list[0], list.drop(2), repeatAll = false); queue = g.left(list[1], queue.drop(1), repeatAll = false)
        assertEquals("d", queue.ids())
        queue = g.turned(true, list[2], queue); assertEquals("dab", queue.ids())
        assertEquals("d", g.turned(false, list[2], queue).ids())
    }

    @Test fun anotherListStartsAfresh() {
        val g = GoingRound(); g.left(s("x"), emptyList(), true); g.newList()
        assertEquals("b", g.turned(true, list[0], listOf(list[1])).ids())
    }
}
