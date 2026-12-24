package dev.myair.sessionpage

import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.ThreadChange.Delta
import dev.myair.sessionview.ThreadChange.Reset
import dev.myair.sessionview.ThreadChange.TurnChanged
import dev.myair.sessionview.Turn
import dev.myair.sessionview.TurnState
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class PageQueueTest {
    private fun turn(id: String, state: TurnState = TurnState.WORKING) = Turn(id, null, state, Instant.EPOCH, null, emptyList())
    private fun taken(vararg changes: ThreadChange) = PageQueue().apply { changes.forEach(::add) }.take()

    @Test
    fun `pieces of one text join and those of another stay apart`() {
        assertEquals(listOf(Delta("t", "a", "xyz"), Delta("t", "b", "1")), taken(Delta("t", "a", "x"), Delta("t", "a", "yz"), Delta("t", "b", "1")))
    }

    @Test
    fun `a turn takes the place of its earlier state, so turns keep their order`() {
        val done = TurnChanged(turn("1", TurnState.DONE))
        assertEquals(listOf(done, TurnChanged(turn("2"))), taken(TurnChanged(turn("1")), TurnChanged(turn("2")), done))
    }

    @Test
    fun `text added before a turn's new state is part of it, text added after is kept`() {
        val done = TurnChanged(turn("1", TurnState.DONE))
        assertEquals(listOf(done, Delta("1", "a", "y")), taken(TurnChanged(turn("1")), Delta("1", "a", "x"), done, Delta("1", "a", "y")))
        assertEquals(listOf(Delta("2", "a", "x"), done), taken(Delta("1", "a", "x"), Delta("2", "a", "x"), done))
    }

    @Test
    fun `a whole thread makes what waits needless`() {
        val reset = Reset(listOf(turn("3")))
        assertEquals(listOf(reset, Delta("3", "a", "x")), taken(TurnChanged(turn("1")), Delta("1", "a", "x"), reset, Delta("3", "a", "x")))
    }

    @Test
    fun `what was taken does not come again`() {
        val queue = PageQueue().apply { add(Delta("t", "a", "x")) }
        queue.take()
        queue.add(Delta("t", "a", "y"))
        assertEquals(listOf<ThreadChange>(Delta("t", "a", "y")), queue.take())
    }
}
