package dev.myair.editor

import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import java.awt.Color

internal val SEARCH_HIGHLIGHT_BG: Color = JBColor(0xFFE866, 0x6E5600)
internal val SEARCH_HIGHLIGHT_FG: Color = JBColor(0x1E1F22, 0xFFFFFF)

internal fun searchHighlightBgHex(): String = "#" + ColorUtil.toHex(SEARCH_HIGHLIGHT_BG)
internal fun searchHighlightFgHex(): String = "#" + ColorUtil.toHex(SEARCH_HIGHLIGHT_FG)

/**
 * Finds all case-insensitive occurrences of every non-empty word in [words] within [text],
 * returning sorted, non-overlapping inclusive ranges (overlapping or adjacent matches merged).
 */
internal fun findMatchRanges(text: String, words: List<String>): List<IntRange> {
    if (text.isEmpty() || words.isEmpty()) return emptyList()
    val raw = mutableListOf<IntRange>()
    for (word in words) {
        if (word.isEmpty()) continue
        var start = 0
        while (start <= text.length - word.length) {
            val idx = text.indexOf(word, start, ignoreCase = true)
            if (idx < 0) break
            raw.add(idx until (idx + word.length))
            start = idx + word.length
        }
    }
    if (raw.size <= 1) return raw
    raw.sortWith(compareBy<IntRange> { it.first }.thenBy { it.last })
    val merged = ArrayList<IntRange>(raw.size)
    var current = raw[0]
    for (i in 1 until raw.size) {
        val next = raw[i]
        if (next.first <= current.last + 1) {
            if (next.last > current.last) current = current.first..next.last
        } else {
            merged.add(current)
            current = next
        }
    }
    merged.add(current)
    return merged
}

private val INLINE_TAGS = setOf(
    "span", "b", "strong", "i", "em", "u", "s", "del", "ins",
    "code", "a", "sub", "sup", "small", "mark", "abbr", "kbd", "samp", "var", "font", "tt",
)

private sealed interface RunPart {
    val raw: String
    data class Tag(override val raw: String) : RunPart
    data class Text(override val raw: String) : RunPart
}

private data class DecodedUnit(val decodedStart: Int, val decodedLen: Int, val rawStart: Int, val rawEnd: Int)

/**
 * Wraps every case-insensitive occurrence of [words] in the visible text of [html] with
 * `<span style="background-color:[bgHex];color:[fgHex]">...</span>`, never matching inside
 * HTML tags, attributes, or entity names, and supporting matches that span inline tags.
 */
internal fun highlightHtml(html: String, words: List<String>, bgHex: String, fgHex: String): String {
    if (html.isEmpty() || words.isEmpty() || words.all { it.isEmpty() }) return html
    val openSpan = "<span style=\"background-color:$bgHex;color:$fgHex\">"
    val out = StringBuilder(html.length + 64)
    val run = mutableListOf<RunPart>()

    fun flushRun() {
        if (run.isEmpty()) return
        appendHighlightedRun(out, run, words, openSpan)
        run.clear()
    }

    var i = 0
    while (i < html.length) {
        if (html[i] == '<') {
            if (html.startsWith("<!--", i)) {
                val end = html.indexOf("-->", i + 4)
                val close = if (end < 0) html.length else end + 3
                flushRun()
                out.append(html, i, close)
                i = close
                continue
            }
            val tagEnd = findTagEnd(html, i)
            if (tagEnd < 0) {
                run.add(RunPart.Text(html.substring(i)))
                break
            }
            val rawTag = html.substring(i, tagEnd + 1)
            val name = extractTagName(rawTag)
            if ((name == "style" || name == "script") && !rawTag.startsWith("</")) {
                flushRun()
                val closeTag = "</$name>"
                val closeIdx = html.indexOf(closeTag, tagEnd + 1, ignoreCase = true)
                val end = if (closeIdx < 0) html.length else closeIdx + closeTag.length
                out.append(html, i, end)
                i = end
                continue
            }
            if (name in INLINE_TAGS) {
                run.add(RunPart.Tag(rawTag))
            } else {
                flushRun()
                out.append(rawTag)
            }
            i = tagEnd + 1
        } else {
            val nextTag = html.indexOf('<', i)
            val end = if (nextTag < 0) html.length else nextTag
            run.add(RunPart.Text(html.substring(i, end)))
            i = end
        }
    }
    flushRun()
    return out.toString()
}

private fun appendHighlightedRun(out: StringBuilder, run: List<RunPart>, words: List<String>, openSpan: String) {
    val decoded = StringBuilder()
    val partUnits = arrayOfNulls<List<DecodedUnit>>(run.size)

    for (idx in run.indices) {
        val part = run[idx] as? RunPart.Text ?: continue
        val raw = part.raw
        val units = ArrayList<DecodedUnit>(raw.length)
        var pos = 0
        while (pos < raw.length) {
            val entity = if (raw[pos] == '&') decodeEntityAt(raw, pos) else null
            if (entity != null) {
                val (text, nextPos) = entity
                units.add(DecodedUnit(decoded.length, text.length, pos, nextPos))
                decoded.append(text)
                pos = nextPos
            } else {
                units.add(DecodedUnit(decoded.length, 1, pos, pos + 1))
                decoded.append(raw[pos])
                pos++
            }
        }
        partUnits[idx] = units
    }

    if (decoded.isEmpty()) {
        for (part in run) out.append(part.raw)
        return
    }

    val ranges = findMatchRanges(decoded.toString(), words)
    if (ranges.isEmpty()) {
        for (part in run) out.append(part.raw)
        return
    }

    val matched = BooleanArray(decoded.length)
    for (range in ranges) {
        for (k in range) matched[k] = true
    }

    for (idx in run.indices) {
        val part = run[idx]
        if (part is RunPart.Tag) {
            out.append(part.raw)
            continue
        }
        val raw = part.raw
        val units = partUnits[idx] ?: continue
        var inHighlight = false
        for (unit in units) {
            var unitMatched = false
            for (k in unit.decodedStart until unit.decodedStart + unit.decodedLen) {
                if (matched[k]) {
                    unitMatched = true
                    break
                }
            }
            if (unitMatched && !inHighlight) {
                out.append(openSpan)
                inHighlight = true
            } else if (!unitMatched && inHighlight) {
                out.append("</span>")
                inHighlight = false
            }
            out.append(raw, unit.rawStart, unit.rawEnd)
        }
        if (inHighlight) out.append("</span>")
    }
}

private fun findTagEnd(html: String, start: Int): Int {
    var quote: Char? = null
    for (i in start + 1 until html.length) {
        val c = html[i]
        if (quote != null) {
            if (c == quote) quote = null
        } else {
            when (c) {
                '"', '\'' -> quote = c
                '>' -> return i
            }
        }
    }
    return -1
}

private fun extractTagName(rawTag: String): String {
    var i = 1
    if (i < rawTag.length && rawTag[i] == '/') i++
    val start = i
    while (i < rawTag.length && rawTag[i].isLetterOrDigit()) i++
    return rawTag.substring(start, i).lowercase()
}

private fun decodeEntityAt(raw: String, start: Int): Pair<String, Int>? {
    val semi = raw.indexOf(';', start + 1)
    if (semi < 0 || semi - start > 12) return null
    val body = raw.substring(start + 1, semi)
    if (body.isEmpty()) return null
    val decoded: String = when {
        body.startsWith("#x", ignoreCase = true) -> {
            val cp = body.substring(2).toIntOrNull(16) ?: return null
            if (!Character.isValidCodePoint(cp)) return null
            String(Character.toChars(cp))
        }
        body.startsWith("#") -> {
            val cp = body.substring(1).toIntOrNull(10) ?: return null
            if (!Character.isValidCodePoint(cp)) return null
            String(Character.toChars(cp))
        }
        else -> NAMED_ENTITIES[body] ?: return null
    }
    return decoded to (semi + 1)
}

private val NAMED_ENTITIES = mapOf(
    "amp" to "&",
    "lt" to "<",
    "gt" to ">",
    "quot" to "\"",
    "apos" to "'",
    "nbsp" to "\u00A0",
)
