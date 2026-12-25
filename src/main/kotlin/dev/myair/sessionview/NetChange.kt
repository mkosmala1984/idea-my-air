package dev.myair.sessionview

/** Lines [added] and [removed] by several changes of one file together, and the changed parts before and after them. */
internal class NetChange(val added: Int, val removed: Int, val before: String, val after: String)

/**
 * What [changes] of one file, in their order, come to together: a line changed twice counts once and one put back not at
 * all. Null when claude did not record the lines of a change, or when they do not fit on each other because something else
 * changed the file in between. The file itself is not needed: lines no change touched are only counted.
 */
internal fun netChange(changes: List<FileChange>): NetChange? {
    val file = SparseFile(exists = changes.first().kind != FileChange.Kind.CREATE)
    return if (changes.all(file::apply)) file.net() else null
}

private const val PARTED = "...\n"

/** A file of which only the lines that patches name are known. */
private class SparseFile(exists: Boolean) {
    /** A line, [original] being its place in the first version, or null for one that was added. */
    private class Line(val text: String, val original: Int?)

    /** Untouched lines from [from] of the first version up to [to]. */
    private class Run(val from: Int, val to: Int)

    /** Each is a [Line] or a [Run]. */
    private val parts = ArrayList<Any>()
    private val removed = HashMap<Int, String>()

    /** How many lines the first version had; [ENDLESS] as long as that is not known. */
    private var originals = if (exists) ENDLESS else 0

    init {
        if (exists) parts += Run(0, ENDLESS)
    }

    fun apply(change: FileChange): Boolean {
        if (change.kind == FileChange.Kind.CREATE && parts.isNotEmpty()) return false
        val lines = change.content?.let { content -> listOf(FileHunk(1, 1, linesOf(content).map { "+$it" })) } ?: change.hunks ?: return false
        if (!lines.all(::apply)) return false
        if (change.kind == FileChange.Kind.DELETE) {
            // What is left are the lines behind the file's end.
            val rest = parts.singleOrNull() as? Run ?: return parts.isEmpty()
            originals = rest.from
            parts.clear()
        }
        return true
    }

    /** Hunks are applied from the first on, so the lines above one are already as in the new version. */
    private fun apply(hunk: FileHunk): Boolean {
        var at = placeOf(hunk.start(old = false)) ?: return false
        for (line in hunk.lines) {
            val text = line.substring(1)
            if (line[0] == '+') {
                parts.add(at++, Line(text, null))
                continue
            }
            val known = lineAt(at, text) ?: return false
            if (line[0] == ' ') at++
            else {
                parts.removeAt(at)
                if (known.original != null) removed[known.original] = known.text
            }
        }
        return true
    }

    /** The index in [parts] of line [number], from 0. */
    private fun placeOf(number: Int): Int? {
        var left = number
        for (i in parts.indices) {
            if (left == 0) return i
            when (val part = parts[i]) {
                is Line -> left--
                is Run -> {
                    if (left < part.to - part.from) {
                        parts[i] = Run(part.from, part.from + left)
                        parts.add(i + 1, Run(part.from + left, part.to))
                        return i + 1
                    }
                    left -= part.to - part.from
                }
            }
        }
        return if (left == 0) parts.size else null
    }

    /** The line at [index], which a patch says is [text]; null when it is known to be another one. */
    private fun lineAt(index: Int, text: String): Line? {
        when (val part = parts.getOrNull(index) ?: return null) {
            is Line -> return part.takeIf { untabbed(it.text) == untabbed(text) }
            is Run -> {
                val line = Line(text, part.from)
                parts[index] = line
                if (part.from + 1 < part.to) parts.add(index + 1, Run(part.from + 1, part.to))
                return line
            }
            else -> error("no part of a file: $part")
        }
    }

    fun net(): NetChange {
        var added = 0
        var gone = 0
        val before = StringBuilder()
        val after = StringBuilder()
        val new = ArrayList<String>()
        var next = 0
        /** Compares what stood before line [upTo] of the first version with what stands there now. */
        fun close(upTo: Int) {
            val old = (next until upTo).map { removed.getValue(it) }
            for (difference in differences(old.map(::untabbed), new.map(::untabbed))) {
                added += difference.added
                gone += difference.removed
            }
            old.forEach(before::append)
            new.forEach(after::append)
            new.clear()
        }
        for (part in parts) when (part) {
            is Line -> if (part.original == null) new += part.text else {
                close(part.original)
                next = part.original + 1
                before.append(part.text)
                after.append(part.text)
            }
            is Run -> {
                close(part.from)
                next = part.to
                for (side in listOf(before, after)) if (side.isNotEmpty() && part.to != ENDLESS) side.append(PARTED)
            }
        }
        if (originals != ENDLESS) close(originals)
        return NetChange(added, gone, before.toString(), after.toString())
    }

    private companion object {
        const val ENDLESS = Int.MAX_VALUE
    }
}

/** The line, from 0, at which the hunk begins in the version named by [old]. A side without lines is that of an empty file, or has none around it. */
internal fun FileHunk.start(old: Boolean): Int = maxOf(0, (if (old) oldStart else newStart) - 1)
