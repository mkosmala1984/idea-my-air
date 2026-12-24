package dev.myair.sessionpage

import dev.myair.sessionview.ThreadChange

/**
 * What the page still has to be told, shortened while it waits: a whole thread makes everything before it needless, a turn
 * takes the place of its earlier state and of the text added to that, and pieces of one text join. Not thread-safe.
 */
class PageQueue {
    private val waiting = ArrayList<ThreadChange>()

    fun add(change: ThreadChange) {
        when (change) {
            is ThreadChange.Reset -> waiting.clear()
            is ThreadChange.TurnChanged -> {
                waiting.removeIf { it is ThreadChange.Delta && it.turn == change.turn.id }
                val earlier = waiting.indexOfFirst { it is ThreadChange.TurnChanged && it.turn.id == change.turn.id }
                if (earlier >= 0) {
                    // In its place, as the page adds a turn it does not know at the end.
                    waiting[earlier] = change
                    return
                }
            }
            is ThreadChange.Delta -> {
                val last = waiting.lastOrNull()
                if (last is ThreadChange.Delta && last.turn == change.turn && last.item == change.item) {
                    waiting[waiting.lastIndex] = last.copy(text = last.text + change.text)
                    return
                }
            }
        }
        waiting += change
    }

    /** Everything added since the last call, in order. */
    fun take(): List<ThreadChange> = waiting.toList().also { waiting.clear() }
}
