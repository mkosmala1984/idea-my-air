package dev.myair.remarks

import dev.myair.sessionview.differences
import dev.myair.sessionview.fileKey
import dev.myair.sessionview.linesOf
import java.util.UUID

/** Where a remark stands in a diff: its last line there, and whether its lines were found at all. */
data class RemarkPlace(val last: Int, val found: Boolean)

/**
 * The diff of one file of turn [turn] as remarks see it. [before] and [after] are the texts of its two sides, null for a
 * side without a file; [whole] when they are the whole file rather than its changed parts.
 */
class RemarkedFile(val turn: String, val path: String, val shown: String, private val before: String?, private val after: String?, private val whole: Boolean) {
    private val lines = mapOf(RemarkSide.BEFORE to shownLines(before), RemarkSide.AFTER to shownLines(after))
    private val sum = after?.takeIf { whole }?.let(::contentSum)

    /** The lines of [before] that the turn removed or changed. */
    private val removed: Set<Int> by lazy {
        differences(linesOf(before.orEmpty()), linesOf(after.orEmpty())).flatMapTo(HashSet()) { it.from until it.from + it.removed }
    }

    fun has(side: RemarkSide, line: Int): Boolean = line in lines.getValue(side).indices

    /** A remark without a text yet about the lines [first] to [last] of [side], counted from 0. */
    fun remark(side: RemarkSide, first: Int, last: Int): Remark {
        require(has(side, first) && has(side, last)) { "$shown has no lines $first to $last ${side.wire} the turn" }
        return Remark(
            UUID.randomUUID().toString(), turn, path, shown, side, first, last, whole,
            removed = side == RemarkSide.BEFORE && (first..last).any { it in removed },
            quote = lines.getValue(side).subList(first, last + 1).joinToString("\n"), sum = sum, text = "",
        )
    }

    fun holds(remark: Remark): Boolean = remark.turn == turn && fileKey(remark.path) == fileKey(path)

    /**
     * Where [remark] of this file stands. This diff may show other text than the one it was written in: claude deletes the
     * backups the whole file came from after a while. Then the nearest place with the same lines counts.
     */
    fun placeOf(remark: Remark): RemarkPlace {
        val shown = lines.getValue(remark.side)
        val quote = remark.quote.split("\n")
        val at = (0..shown.size - quote.size).filter { shown.subList(it, it + quote.size) == quote }.minByOrNull { kotlin.math.abs(it - remark.first) }
        return if (at != null) RemarkPlace(at + quote.size - 1, true) else RemarkPlace(remark.last.coerceIn(0, (shown.size - 1).coerceAtLeast(0)), false)
    }

    private fun shownLines(text: String?) = if (text.isNullOrEmpty()) emptyList() else text.removeSuffix("\n").split("\n")
}

/**
 * The lines a remark on [selected] is about, where [locate] says which side and line of the file each of them shows: a view
 * with both sides in one mixes them. The side of the last line counts, and what the other side has in between is left out.
 */
fun remarkedLines(selected: IntRange, locate: (Int) -> Pair<RemarkSide, Int>?): Triple<RemarkSide, Int, Int>? {
    val (side, last) = selected.reversed().firstNotNullOfOrNull(locate) ?: return null
    val first = selected.firstNotNullOf { line -> locate(line)?.takeIf { it.first == side }?.second }
    return Triple(side, first, last)
}
