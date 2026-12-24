package dev.myair.sessionpage

import dev.myair.sessionview.Patch

/** The two sides of an edit's diff; [whole] when they are the whole file, else only the parts the edit touched. */
data class EditTexts(val before: String, val after: String, val whole: Boolean)

/**
 * The file as it was before and after the edit [patch] made. [current] is what the file holds now, null when it is gone:
 * while it still has the edit where it was made, the whole file is shown with the edit taken back on the left; one
 * changed there since shows the parts of the patch alone.
 */
fun editTexts(patch: Patch, current: String?): EditTexts {
    val lines = current?.replace("\r\n", "\n")?.split('\n')
    if (lines != null) takenBack(patch, lines)?.let { return EditTexts(it.joinToString("\n"), lines.joinToString("\n"), whole = true) }
    fun side(sign: Char) = patch.hunks.joinToString("\n...\n") { hunk -> hunk.lines.filter { it[0] == ' ' || it[0] == sign }.joinToString("\n") { it.drop(1) } }
    return EditTexts(side('-'), side('+'), whole = false)
}

/** [lines] without the edit; null when they do not hold it. */
private fun takenBack(patch: Patch, lines: List<String>): List<String>? {
    val before = lines.toMutableList()
    // From the last hunk up, so the places of the others stay right.
    for (hunk in patch.hunks.sortedByDescending { it.newStart }) {
        val new = hunk.lines.filter { it[0] != '-' }.map { it.drop(1) }
        // A hunk that leaves nothing names the line before it.
        val from = if (new.isEmpty()) hunk.newStart else hunk.newStart - 1
        if (from < 0 || from + new.size > before.size || before.subList(from, from + new.size) != new) return null
        val place = before.subList(from, from + new.size)
        place.clear()
        place.addAll(hunk.lines.filter { it[0] != '+' }.map { it.drop(1) })
    }
    return before
}
