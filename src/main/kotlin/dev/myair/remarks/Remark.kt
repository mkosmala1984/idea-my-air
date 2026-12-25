package dev.myair.remarks

import dev.myair.sessionview.fileKey
import java.security.MessageDigest

enum class RemarkSide(val wire: String) { BEFORE("before"), AFTER("after") }

/**
 * What the user wrote about the lines [first] to [last], counted from 0, of one side of the diff of [path] in turn [turn].
 * [quote] are these lines, joined by `\n`. [whole] when that side was the whole file: only then the numbers are those of the
 * file. [removed] when the lines are of the side before the turn and the turn changed or removed any of them. [sum] is the
 * [contentSum] of the file as the turn left it, null when the turn deleted it or claude did not record it whole.
 * [shown] is the path as the user and claude read it.
 */
data class Remark(
    val id: String, val turn: String, val path: String, val shown: String, val side: RemarkSide, val first: Int, val last: Int,
    val whole: Boolean, val removed: Boolean, val quote: String, val sum: String?, val text: String,
) {
    init {
        require(first in 0..last) { "no lines $first to $last" }
    }

    /** `lines 12-14`, or without numbers where they are not those of the file. */
    val place: String get() {
        val many = last > first
        val numbers = if (!whole) "" else if (many) " ${first + 1}-${last + 1}" else " ${first + 1}"
        val lines = if (many) "lines" else "line"
        val one = if (many || whole) "" else "a "
        return if (removed) "${one}removed $lines$numbers" else "$one$lines$numbers"
    }
}

/** What tells one content of a file from another; the kind of its line breaks and a byte order mark do not count. */
fun contentSum(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.removePrefix("\uFEFF").replace("\r\n", "\n").toByteArray()).joinToString("") { "%02x".format(it) }

/** A remarked file as it is when the message is written, against [Remark.sum]. */
enum class FileNow { SAME, CHANGED, GONE, UNREADABLE }

/** [now] is the [contentSum] of the file, null when there is none. A file not known whole may always have changed. */
fun fileNow(remark: Remark, now: String?): FileNow = when {
    remark.whole && now == remark.sum -> FileNow.SAME
    now == null -> FileNow.GONE
    else -> FileNow.CHANGED
}

/** The message that brings [remarks] to claude, file by file in the order of their lines; [now] tells of the file of each. */
fun remarksMessage(remarks: List<Remark>, now: (Remark) -> FileNow): String {
    require(remarks.isNotEmpty()) { "no remarks to write a message of" }
    val files = remarks.groupBy { it.turn to fileKey(it.path) }.values.flatMap { it.sortedWith(compareBy({ it.side }, { it.first }, { it.last })) }
    val count = if (remarks.size == 1) "My remark" else "My ${remarks.size} remarks"
    val numbers = if (remarks.any { it.whole }) " Line numbers are those right after the turn that changed the file, of removed lines those right before it." else ""
    return "$count on lines of files you changed.$numbers\n\n" + files.joinToString("\n\n") { remarkText(it, now(it)) }
}

private fun remarkText(remark: Remark, now: FileNow): String {
    val where = when {
        !remark.whole -> "${remark.shown}, ${remark.place}, numbers unknown, indentation may differ"
        remark.side == RemarkSide.AFTER -> "${remark.shown}:${remark.first + 1}" + if (remark.last > remark.first) "-${remark.last + 1}" else ""
        remark.removed -> "${remark.shown}, ${remark.place}"
        else -> "${remark.shown}, ${remark.place} as before the turn"
    }
    val change = when {
        now == FileNow.SAME -> ""
        now == FileNow.GONE -> " (the file is not there any more)"
        !remark.whole -> " (go by the quoted text)"
        now == FileNow.CHANGED -> " (the file has changed since then: go by the quoted text, not by the line numbers)"
        else -> " (the file may have changed since then: go by the quoted text, not by the line numbers)"
    }
    val quote = shortened(remark.quote)
    val fence = fenceOf(quote)
    return "$where$change\n$fence\n$quote\n$fence\n${remark.text.trim()}"
}

/** The ends of a long quote: claude has the file, and the message stays one the user can check. */
private fun shortened(quote: String): String {
    val lines = quote.split("\n")
    if (lines.size <= MAX_QUOTED) return quote
    val end = MAX_QUOTED / 2
    return (lines.take(end) + "[... ${lines.size - 2 * end} lines left out ...]" + lines.takeLast(end)).joinToString("\n")
}

/** Longer than any run of backticks in [quote], which therefore cannot end it. */
private fun fenceOf(quote: String) = "`".repeat(maxOf(3, 1 + (Regex("`+").findAll(quote).maxOfOrNull { it.value.length } ?: 0)))

private const val MAX_QUOTED = 40
