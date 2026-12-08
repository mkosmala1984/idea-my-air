package dev.myair.planview

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import dev.myair.actions.Git
import java.awt.Color
import java.nio.file.Path

/** Semantic colours and editor font family [codeshapeHtml] paints with; colours are `#rrggbb`. */
data class CodeshapeColors(
    val text: String = "#24292f",
    val guide: String,
    val heading: String,
    val conjunction: String,
    val negation: String,
    val uncertainty: String,
    val number: String,
    val quote: String,
    val comment: String,
    val codeBg: String,
    val codeFg: String,
    val jiraFg: String = "#1d4ed8",
    val jiraBg: String = "#eff6ff",
    val branchFg: String = "#047857",
    val branchBg: String = "#ecfdf5",
    val fontFamily: String = "JetBrains Mono",
) {
    companion object {
        private val TEXT = JBColor(0x24292F, 0xD4D8E0)
        private val GUIDE = JBColor(0xD8DCE4, 0x353840)
        private val HEADING = JBColor(0x6D28D9, 0xA78BFA)
        private val CONJUNCTION = JBColor(0x7C3AED, 0xA78BFA)
        private val NEGATION = JBColor(0xBE185D, 0xF472B6)
        private val UNCERTAINTY = JBColor(0xB45309, 0xFBBF24)
        private val NUMBER = JBColor(0xB45309, 0xFB923C)
        private val QUOTE = JBColor(0x15803D, 0x4ADE80)
        private val COMMENT = JBColor(0x6B7280, 0x7A7E85)
        private val CODE_BG = JBColor(0xF1F3F6, 0x2B2E34)
        private val CODE_FG = JBColor(0x0969DA, 0x79C0FF)
        private val JIRA_FG = JBColor(0x1D4ED8, 0x60A5FA)
        private val JIRA_BG = JBColor(0xEFF6FF, 0x1B314E)
        private val BRANCH_FG = JBColor(0x047857, 0x34D399)
        private val BRANCH_BG = JBColor(0xECFDF5, 0x133329)

        /** Read from the current theme, so a panel built after a theme change takes the new one. */
        fun current() = CodeshapeColors(
            text = hex(TEXT),
            guide = hex(GUIDE),
            heading = hex(HEADING),
            conjunction = hex(CONJUNCTION),
            negation = hex(NEGATION),
            uncertainty = hex(UNCERTAINTY),
            number = hex(NUMBER),
            quote = hex(QUOTE),
            comment = hex(COMMENT),
            codeBg = hex(CODE_BG),
            codeFg = hex(CODE_FG),
            jiraFg = hex(JIRA_FG),
            jiraBg = hex(JIRA_BG),
            branchFg = hex(BRANCH_FG),
            branchBg = hex(BRANCH_BG),
            fontFamily = EditorColorsManager.getInstance().globalScheme.editorFontName,
        )

        private fun hex(color: Color) = "#" + ColorUtil.toHex(color)
    }
}

/** Optional repository context used by [codeshapeHtml] to highlight known git branch names. */
data class CodeshapeContext(val branches: Set<String> = emptySet()) {
    internal val branchesByStart: Map<Char, List<String>> = branches
        .asSequence()
        .filter { it.length >= 2 }
        .sortedByDescending { it.length }
        .groupBy { it[0] }

    companion object {
        val EMPTY = CodeshapeContext()
    }
}

/** Reads local and remote branch names for the repository at [dir], returning empty when [dir] is not a git repo. */
fun readRepoBranches(dir: Path): Set<String> = runCatching {
    val repo = Git.repo(dir)
    extractBranchNames(repo.branches, Git.remotes(repo.mainRoot).toSet())
}.getOrDefault(emptySet())

/** Extracts local and remote branch names (plus short names without the remote prefix) from [branches]. */
internal fun extractBranchNames(branches: Iterable<String>, remotes: Set<String> = emptySet()): Set<String> = buildSet {
    for (raw in branches) {
        val name = raw.trim()
        if (name.length < 2) continue
        add(name)
        val slash = name.indexOf('/')
        if (slash > 0 && slash + 1 < name.length) {
            val prefix = name.substring(0, slash)
            if (remotes.isEmpty() && prefix == "origin" || prefix in remotes) {
                val shortName = name.substring(slash + 1)
                if (shortName.length >= 2) add(shortName)
            }
        }
    }
}

/** One shaped block produced from Markdown input before rendering to HTML. */
internal sealed interface CodeshapeBlock {
    data object Blank : CodeshapeBlock
    data class Heading(val level: Int, val text: String) : CodeshapeBlock
    data class CodeBlock(val code: String) : CodeshapeBlock
    data class Line(val indent: Int, val text: String, val isComment: Boolean = false) : CodeshapeBlock
}

/**
 * Renders [markdown] as codeshape HTML for a Swing `JEditorPane` (monospace, indented clauses with vertical guides,
 * semantic token highlighting, no line-number gutter). Fenced code blocks are kept verbatim.
 */
fun codeshapeHtml(markdown: String, colors: CodeshapeColors, context: CodeshapeContext = CodeshapeContext.EMPTY): String {
    val blocks = formatCodeshape(markdown)
    if (blocks.isEmpty()) return ""
    val out = StringBuilder()
    val family = escapeHtml(colors.fontFamily.replace("'", ""))
    out.append("<div style=\"font-family:'$family',monospace;font-size:100%;color:${colors.text}\">")
    for (block in blocks) {
        when (block) {
            CodeshapeBlock.Blank -> out.append("<div style=\"height:10px\"></div>")
            is CodeshapeBlock.Heading -> {
                val hashes = "#".repeat(block.level)
                val size = HEADING_PCT[block.level] ?: 100
                out.append("<div style=\"font-size:${size}%;font-weight:bold;margin-top:6px;margin-bottom:3px\">")
                out.append("<span style=\"color:${colors.heading}\">$hashes</span> ")
                out.append(highlightInline(block.text, colors, context))
                out.append("</div>")
            }
            is CodeshapeBlock.CodeBlock -> {
                out.append("<pre style=\"background-color:${colors.codeBg};padding:8px 10px;margin-top:6px;margin-bottom:6px\">")
                out.append(escapeHtml(block.code))
                out.append("</pre>")
            }
            is CodeshapeBlock.Line -> {
                val content = if (block.isComment) {
                    "<span style=\"color:${colors.comment};font-style:italic\">${highlightComment(block.text, colors, context)}</span>"
                } else {
                    highlightInline(block.text, colors, context)
                }
                appendIndentedLine(out, block.indent, content, colors.guide)
            }
        }
    }
    out.append("</div>")
    return out.toString()
}

private fun appendIndentedLine(out: StringBuilder, indent: Int, htmlContent: String, guideColor: String) {
    val depth = indent.coerceAtMost(MAX_INDENT)
    if (depth == 0) {
        out.append("<div style=\"margin:0;padding:2px 0\">").append(htmlContent).append("</div>")
        return
    }
    repeat(depth) { level ->
        val marginLeft = if (level == 0) 6 else 4
        out.append("<div style=\"margin:0 0 0 ${marginLeft}px;padding:2px 0 2px 12px;border-left:1px solid $guideColor\">")
    }
    out.append(htmlContent)
    repeat(depth) { out.append("</div>") }
}

/** Splits Markdown into codeshape blocks, keeping fenced code intact and shaping prose into indented clauses. */
internal fun formatCodeshape(markdown: String): List<CodeshapeBlock> {
    val rawLines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val blocks = mutableListOf<CodeshapeBlock>()
    val paragraph = mutableListOf<String>()

    fun flushParagraph() {
        if (paragraph.isEmpty()) return
        val joined = paragraph.joinToString(" ") { it.trim() }.trim()
        paragraph.clear()
        if (joined.isNotEmpty()) blocks += shapeProse(joined, baseIndent = 0)
    }

    var i = 0
    while (i < rawLines.size) {
        val line = rawLines[i]
        val trimmed = line.trim()

        // Fenced code block (``` or ~~~)
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
            flushParagraph()
            val fence = trimmed.take(3)
            val codeLines = mutableListOf<String>()
            i++
            while (i < rawLines.size && !rawLines[i].trim().startsWith(fence)) {
                codeLines += rawLines[i]
                i++
            }
            blocks += CodeshapeBlock.CodeBlock(codeLines.joinToString("\n"))
            i++
            continue
        }

        // Blank line
        if (trimmed.isEmpty()) {
            flushParagraph()
            if (blocks.isNotEmpty() && blocks.last() != CodeshapeBlock.Blank) {
                blocks += CodeshapeBlock.Blank
            }
            i++
            continue
        }

        // Heading (# .. ######)
        val heading = HEADING_RE.matchEntire(trimmed)
        if (heading != null) {
            flushParagraph()
            blocks += CodeshapeBlock.Heading(heading.groupValues[1].length, heading.groupValues[2].trim())
            i++
            continue
        }

        // Blockquote (> ...)
        if (trimmed.startsWith(">")) {
            flushParagraph()
            val quoteText = trimmed.removePrefix(">").trim()
            if (quoteText.isNotEmpty()) blocks += shapeProse(quoteText, baseIndent = 1)
            i++
            continue
        }

        // List item (- / * / + / 1.)
        val listMatch = LIST_ITEM_RE.matchEntire(line)
        if (listMatch != null) {
            flushParagraph()
            val leadingIndent = (listMatch.groupValues[1].length / 2).coerceAtMost(2)
            val marker = listMatch.groupValues[2]
            val itemText = listMatch.groupValues[3].trim()
            val shaped = shapeProse(itemText, baseIndent = leadingIndent)
            shaped.forEachIndexed { idx, shapedLine ->
                if (idx == 0) {
                    blocks += shapedLine.copy(text = "$marker ${shapedLine.text}")
                } else {
                    blocks += shapedLine.copy(indent = (shapedLine.indent).coerceAtLeast(leadingIndent + 1))
                }
            }
            i++
            continue
        }

        paragraph += trimmed
        i++
    }
    flushParagraph()
    if (blocks.lastOrNull() == CodeshapeBlock.Blank) blocks.removeLast()
    return blocks
}

/** Shapes a single prose paragraph into indented statement/clause lines. */
internal fun shapeProse(text: String, baseIndent: Int = 0): List<CodeshapeBlock.Line> {
    val result = mutableListOf<CodeshapeBlock.Line>()
    val sentences = splitSentences(text)
    for (sentence in sentences) {
        val clauses = splitClauses(sentence, baseIndent)
        for (clause in clauses) {
            if (clause.isComment) {
                result += clause
            } else {
                result += wrapLongLine(clause)
            }
        }
    }
    return result
}

/** Splits prose into sentences on `.`, `?`, `!` followed by whitespace, skipping protected spans and abbreviations. */
private fun splitSentences(text: String): List<String> {
    val protected = protectedRanges(text)
    val out = mutableListOf<String>()
    var start = 0
    var i = 0
    while (i < text.length) {
        if (isProtected(i, protected)) {
            i++
            continue
        }
        val ch = text[i]
        if ((ch == '.' || ch == '?' || ch == '!') && i + 1 < text.length && text[i + 1].isWhitespace()) {
            val isAbbrev = ch == '.' && isAbbreviation(text, i)
            val segLen = i + 1 - start
            if (!isAbbrev && segLen >= MIN_SENTENCE_LEN) {
                val segment = text.substring(start, i + 1).trim()
                if (segment.isNotEmpty()) out += segment
                var next = i + 1
                while (next < text.length && text[next].isWhitespace()) next++
                start = next
                i = next
                continue
            }
        }
        i++
    }
    val tail = text.substring(start).trim()
    if (tail.isNotEmpty()) out += tail
    return out
}

/** Breaks one sentence into indented clauses (colons, long parentheticals, clause-leading conjunctions, commas). */
private fun splitClauses(sentence: String, baseIndent: Int): List<CodeshapeBlock.Line> {
    val lines = mutableListOf<CodeshapeBlock.Line>()
    var currentIndent = baseIndent
    var remaining = sentence.trim()

    while (remaining.isNotEmpty()) {
        val protected = protectedRanges(remaining)

        // 1. Standalone parenthetical at the start of remaining text: `(keywords, names, numbers)`
        if (remaining.startsWith("(")) {
            val close = findMatchingParen(remaining, 0)
            if (close != -1 && close >= MIN_STANDALONE_PAREN_LEN) {
                var end = close + 1
                while (end < remaining.length && remaining[end] in ".,;:") end++
                val paren = remaining.substring(0, end).trim()
                lines += CodeshapeBlock.Line(indent = currentIndent.coerceAtLeast(baseIndent + 1).coerceAtMost(baseIndent + 2), text = paren, isComment = true)
                remaining = remaining.substring(end).trim()
                continue
            }
        }

        // 2. Colon followed by space and non-trivial continuation -> split and indent continuation.
        val colonIdx = findColonBreak(remaining, protected)
        if (colonIdx != -1) {
            val head = remaining.substring(0, colonIdx + 1).trim()
            lines += CodeshapeBlock.Line(indent = currentIndent, text = head)
            remaining = remaining.substring(colonIdx + 1).trim()
            currentIndent = (baseIndent + 1).coerceAtMost(MAX_INDENT)
            continue
        }

        // 3. Embedded long parenthetical -> emit text before it only when the line would otherwise be long.
        val parenIdx = if (remaining.length >= MIN_LINE_TO_SPLIT) findLongParenStart(remaining, protected) else -1
        if (parenIdx > 0) {
            val before = remaining.substring(0, parenIdx).trim()
            if (before.isNotEmpty()) lines += CodeshapeBlock.Line(indent = currentIndent, text = before)
            remaining = remaining.substring(parenIdx).trim()
            if (currentIndent == baseIndent) currentIndent = baseIndent + 1
            continue
        }

        // 4. Clause-leading conjunction (EN + PL) or comma break when the remaining text is long enough to split.
        val breakPoint = if (remaining.length >= MIN_LINE_TO_SPLIT) findClauseBreak(remaining, protected) else null
        if (breakPoint != null) {
            val head = remaining.substring(0, breakPoint.splitAt).trim()
            if (head.isNotEmpty()) lines += CodeshapeBlock.Line(indent = currentIndent, text = head)
            remaining = remaining.substring(breakPoint.nextStart).trim()
            currentIndent = (baseIndent + 1).coerceAtMost(MAX_INDENT)
            continue
        }

        lines += CodeshapeBlock.Line(indent = currentIndent, text = remaining)
        break
    }

    return lines
}

private data class BreakPoint(val splitAt: Int, val nextStart: Int)

private fun findColonBreak(text: String, protected: List<IntRange>): Int {
    if (text.length < MIN_COLON_LINE_LEN) return -1
    for (i in 0 until text.length - 1) {
        if (text[i] == ':' && text[i + 1].isWhitespace() && !isProtected(i, protected)) {
            val after = text.substring(i + 1).trim()
            if (after.length >= MIN_COLON_AFTER_LEN) return i
        }
    }
    return -1
}

private fun findLongParenStart(text: String, protected: List<IntRange>): Int {
    var i = 0
    while (i < text.length) {
        if (text[i] == '(' && !isProtected(i, protected)) {
            val close = findMatchingParen(text, i)
            if (close != -1 && (close - i) >= MIN_STANDALONE_PAREN_LEN) return i
        }
        i++
    }
    return -1
}

private fun findClauseBreak(text: String, protected: List<IntRange>): BreakPoint? {
    // Check for comma break or conjunction break, picking the earliest valid break.
    var i = 0
    while (i < text.length) {
        if (isProtected(i, protected)) {
            i++
            continue
        }

        // Comma followed by space: split when left >= 26 and right >= 14.
        if (text[i] == ',' && i + 1 < text.length && text[i + 1].isWhitespace()) {
            val leftLen = i + 1
            val rightLen = text.length - i - 1
            if (leftLen >= MIN_COMMA_LEFT && rightLen >= MIN_CLAUSE_RIGHT) {
                return BreakPoint(splitAt = i + 1, nextStart = i + 1)
            }
        }

        // Word boundary before a clause-leading conjunction.
        if (i >= MIN_CONJUNCTION_LEFT && text[i].isWhitespace() && i + 1 < text.length && text[i + 1].isLetter()) {
            val wordStart = i + 1
            var wordEnd = wordStart
            while (wordEnd < text.length && (text[wordEnd].isLetter() || text[wordEnd] == '\'')) wordEnd++
            val word = text.substring(wordStart, wordEnd).lowercase()
            val rightLen = text.length - wordStart
            if (word in CLAUSE_BREAK_CONJUNCTIONS && rightLen >= MIN_CLAUSE_RIGHT) {
                // Keep a comma right before the conjunction attached to the previous line.
                return BreakPoint(splitAt = i, nextStart = wordStart)
            }
        }
        i++
    }
    return null
}

/** Soft-wraps lines longer than [MAX_LINE_LEN] at a natural preposition or space, indenting the continuation. */
private fun wrapLongLine(line: CodeshapeBlock.Line): List<CodeshapeBlock.Line> {
    if (line.text.length <= MAX_LINE_LEN) return listOf(line)
    val out = mutableListOf<CodeshapeBlock.Line>()
    var remaining = line.text
    var indent = line.indent
    while (remaining.length > MAX_LINE_LEN) {
        val protected = protectedRanges(remaining, includeParens = true)
        val splitIdx = findSoftWrapIndex(remaining, protected) ?: break
        out += CodeshapeBlock.Line(indent = indent, text = remaining.substring(0, splitIdx).trim())
        remaining = remaining.substring(splitIdx).trim()
        indent = (line.indent + 1).coerceAtMost(MAX_INDENT)
    }
    if (remaining.isNotEmpty()) out += CodeshapeBlock.Line(indent = indent, text = remaining)
    return out
}

private fun findSoftWrapIndex(text: String, protected: List<IntRange>): Int? {
    // Prefer breaking right before a preposition in [34..MAX_LINE_LEN].
    val windowStart = (MAX_LINE_LEN / 2).coerceAtLeast(24)
    val windowEnd = MAX_LINE_LEN.coerceAtMost(text.length - 10)
    if (windowEnd <= windowStart) return null

    var prepBreak: Int? = null
    var spaceBreak: Int? = null
    var i = windowStart
    while (i <= windowEnd) {
        if (!isProtected(i, protected) && text[i].isWhitespace() && i + 1 < text.length && !text[i + 1].isWhitespace()) {
            spaceBreak = i
            var wordEnd = i + 1
            while (wordEnd < text.length && text[wordEnd].isLetter()) wordEnd++
            val nextWord = text.substring(i + 1, wordEnd).lowercase()
            if (nextWord in WRAP_PREPOSITIONS) prepBreak = i
        }
        i++
    }
    return prepBreak ?: spaceBreak
}

/** Single-pass inline semantic highlighter for one shaped line. */
internal fun highlightInline(text: String, colors: CodeshapeColors, context: CodeshapeContext = CodeshapeContext.EMPTY): String {
    val out = StringBuilder(text.length + 64)
    var i = 0
    while (i < text.length) {
        val ch = text[i]

        // 1. Inline code: `...` — clean tinted text without heavy background boxes
        if (ch == '`') {
            val end = text.indexOf('`', i + 1)
            if (end != -1) {
                val code = text.substring(i + 1, end)
                out.append("<span style=\"color:${colors.codeFg}\">")
                out.append(escapeHtml(code))
                out.append("</span>")
                i = end + 1
                continue
            }
        }

        // 2. Bold: **...**
        if (ch == '*' && i + 1 < text.length && text[i + 1] == '*') {
            val end = text.indexOf("**", i + 2)
            if (end != -1) {
                out.append("<b>").append(highlightInline(text.substring(i + 2, end), colors, context)).append("</b>")
                i = end + 2
                continue
            }
        }

        // 3. URLs: keep intact so path segments aren't highlighted as branches/numbers
        if (ch == 'h' && (text.startsWith("https://", i) || text.startsWith("http://", i))) {
            val urlMatch = URL_RE.matchAt(text, i)
            if (urlMatch != null) {
                out.append(escapeHtml(urlMatch.value))
                i = urlMatch.range.last + 1
                continue
            }
        }

        // 4. Quoted strings: "..." or „...”
        if (ch == '"' || ch == '„') {
            val closeChar = if (ch == '„') '”' else '"'
            val end = text.indexOf(closeChar, i + 1)
            if (end != -1) {
                val quoted = text.substring(i, end + 1)
                out.append("<span style=\"color:${colors.quote}\">").append(escapeHtml(quoted)).append("</span>")
                i = end + 1
                continue
            }
        }

        // 5. Inline parenthetical: (...) — muted italic, still highlighting Jira keys, branches and inline code inside
        if (ch == '(') {
            val close = findMatchingParen(text, i)
            if (close != -1) {
                val paren = text.substring(i, close + 1)
                out.append("<span style=\"color:${colors.comment};font-style:italic\">")
                    .append(highlightComment(paren, colors, context))
                    .append("</span>")
                i = close + 1
                continue
            }
        }

        // 6. Jira issue keys: e.g. TR-10812, PROJ-42
        if (ch in 'A'..'Z' && (i == 0 || !isIdentifierChar(text[i - 1]))) {
            val jiraMatch = JIRA_KEY_RE.matchAt(text, i)
            if (jiraMatch != null) {
                out.append(jiraBadge(jiraMatch.value, colors))
                i = jiraMatch.range.last + 1
                continue
            }
        }

        // 7. Known git branch names in the session's repository
        val branch = matchBranchAt(text, i, context)
        if (branch != null) {
            out.append(branchBadge(branch, colors))
            i += branch.length
            continue
        }

        // 8. Numbers with optional decimal and unit suffix (e.g. 120, 50%, 500ms, 60s)
        if (ch.isDigit() && (i == 0 || !text[i - 1].isLetterOrDigit())) {
            val match = NUMBER_RE.matchAt(text, i)
            if (match != null) {
                out.append("<span style=\"color:${colors.number}\">").append(escapeHtml(match.value)).append("</span>")
                i = match.range.last + 1
                continue
            }
        }

        // 9. Words (Unicode letters + apostrophe for contractions like don't / can't)
        if (ch.isLetter()) {
            var end = i + 1
            while (end < text.length && (text[end].isLetter() || (text[end] == '\'' && end + 1 < text.length && text[end + 1].isLetter()))) {
                end++
            }
            val word = text.substring(i, end)
            val lower = word.lowercase()
            val color = when {
                lower in NEGATIONS -> colors.negation
                lower in UNCERTAINTY -> colors.uncertainty
                lower in CONJUNCTIONS -> colors.conjunction
                else -> null
            }
            if (color != null) {
                out.append("<span style=\"color:$color\">").append(escapeHtml(word)).append("</span>")
            } else {
                out.append(escapeHtml(word))
            }
            i = end
            continue
        }

        out.append(escapeChar(ch))
        i++
    }
    return out.toString()
}

/** Highlights Jira keys, git branches and inline code inside muted parenthetical comments. */
private fun highlightComment(text: String, colors: CodeshapeColors, context: CodeshapeContext): String {
    val out = StringBuilder(text.length + 32)
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch == '`') {
            val end = text.indexOf('`', i + 1)
            if (end != -1) {
                val code = text.substring(i + 1, end)
                out.append("<span style=\"color:${colors.codeFg};font-style:normal\">")
                out.append(escapeHtml(code))
                out.append("</span>")
                i = end + 1
                continue
            }
        }
        if (ch in 'A'..'Z' && (i == 0 || !isIdentifierChar(text[i - 1]))) {
            val jiraMatch = JIRA_KEY_RE.matchAt(text, i)
            if (jiraMatch != null) {
                out.append(jiraBadge(jiraMatch.value, colors))
                i = jiraMatch.range.last + 1
                continue
            }
        }
        val branch = matchBranchAt(text, i, context)
        if (branch != null) {
            out.append(branchBadge(branch, colors))
            i += branch.length
            continue
        }
        out.append(escapeChar(ch))
        i++
    }
    return out.toString()
}

private fun jiraBadge(key: String, colors: CodeshapeColors): String =
    "<span style=\"background-color:${colors.jiraBg};color:${colors.jiraFg};font-style:normal;font-weight:bold;padding:0 3px\">${escapeHtml(key)}</span>"

private fun branchBadge(branch: String, colors: CodeshapeColors): String =
    "<span style=\"background-color:${colors.branchBg};color:${colors.branchFg};font-style:normal;padding:0 3px\">${escapeHtml(branch)}</span>"

private fun matchBranchAt(text: String, i: Int, context: CodeshapeContext): String? {
    val candidates = context.branchesByStart[text[i]] ?: return null
    if (i > 0 && isBranchChar(text[i - 1])) return null
    for (candidate in candidates) {
        val end = i + candidate.length
        if (end <= text.length && text.regionMatches(i, candidate, 0, candidate.length)) {
            if (isBranchBoundaryAfter(text, end)) return candidate
        }
    }
    return null
}

private fun isBranchBoundaryAfter(text: String, end: Int): Boolean {
    if (end >= text.length) return true
    val ch = text[end]
    if (ch == '.') return end + 1 == text.length || !text[end + 1].isLetterOrDigit()
    return !isBranchChar(ch)
}

private fun isIdentifierChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_' || ch == '-'

private fun isBranchChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '/' || ch == '.'

/** Finds ranges of inline code, quoted strings and optionally parentheticals that should not be split across lines. */
private fun protectedRanges(text: String, includeParens: Boolean = false): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    var i = 0
    while (i < text.length) {
        when (text[i]) {
            '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end != -1) {
                    ranges += i..end
                    i = end + 1
                    continue
                }
            }
            '"' -> {
                val end = text.indexOf('"', i + 1)
                if (end != -1) {
                    ranges += i..end
                    i = end + 1
                    continue
                }
            }
            '„' -> {
                val end = text.indexOf('”', i + 1)
                if (end != -1) {
                    ranges += i..end
                    i = end + 1
                    continue
                }
            }
            '(' -> if (includeParens) {
                val end = findMatchingParen(text, i)
                if (end != -1) {
                    ranges += i..end
                    i = end + 1
                    continue
                }
            }
        }
        i++
    }
    return ranges
}

private fun isProtected(index: Int, ranges: List<IntRange>): Boolean = ranges.any { index in it }

private fun findMatchingParen(text: String, openIndex: Int): Int {
    var depth = 0
    for (i in openIndex until text.length) {
        when (text[i]) {
            '(' -> depth++
            ')' -> {
                depth--
                if (depth == 0) return i
            }
        }
    }
    return -1
}

private fun isAbbreviation(text: String, dotIndex: Int): Boolean {
    var start = dotIndex - 1
    while (start >= 0 && (text[start].isLetter() || text[start] == '.')) start--
    val token = text.substring(start + 1, dotIndex + 1).lowercase()
    return token in ABBREVIATIONS || (token.length == 2 && token[0].isLetter())
}

private fun escapeHtml(s: String): String = buildString(s.length) {
    for (ch in s) append(escapeChar(ch))
}

private fun escapeChar(ch: Char): String = when (ch) {
    '&' -> "&amp;"
    '<' -> "&lt;"
    '>' -> "&gt;"
    '"' -> "&quot;"
    else -> ch.toString()
}

private const val MAX_INDENT = 3
private const val MAX_LINE_LEN = 92
private const val MIN_SENTENCE_LEN = 18
private const val MIN_LINE_TO_SPLIT = 72
private const val MIN_COLON_LINE_LEN = 48
private const val MIN_COLON_AFTER_LEN = 24
private const val MIN_STANDALONE_PAREN_LEN = 28
private const val MIN_CONJUNCTION_LEFT = 28
private const val MIN_COMMA_LEFT = 32
private const val MIN_CLAUSE_RIGHT = 20

private val HEADING_RE = Regex("^(#{1,6})\\s+(.+)$")
private val LIST_ITEM_RE = Regex("^(\\s*)([-*+]|\\d+\\.)\\s+(.+)$")
private val NUMBER_RE = Regex("\\d+(?:\\.\\d+)?(?:%|ms|s|m|h|px|kb|mb|gb)?(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE)
private val JIRA_KEY_RE = Regex("[A-Z][A-Z0-9]{1,9}-\\d+(?![A-Za-z0-9_-])")
private val URL_RE = Regex("https?://[^\\s)\\]\"'<>]+")

private val HEADING_PCT = mapOf(1 to 125, 2 to 115, 3 to 108, 4 to 100, 5 to 100, 6 to 100)

private val ABBREVIATIONS = setOf(
    "e.g.", "i.e.", "etc.", "vs.", "mr.", "mrs.", "ms.", "dr.", "st.",
    "np.", "tzn.", "tj.", "itp.", "itd.", "ok.", "wg.", "m.in.", "prof.", "dr.",
)

private val CONJUNCTIONS = setOf(
    // English
    "and", "or", "but", "so", "because", "although", "though", "while", "whereas", "unless", "otherwise", "yet",
    // Polish (omit single-letter "i" to avoid visual clutter on every Polish sentence)
    "oraz", "lub", "albo", "ale", "lecz", "więc", "zatem", "bo", "ponieważ", "żeby", "aby", "chociaż", "choć", "natomiast", "jednak", "jeśli", "jeżeli",
)

private val CLAUSE_BREAK_CONJUNCTIONS = setOf(
    // English
    "and", "but", "so", "because", "although", "while", "whereas", "unless", "otherwise", "which", "where",
    // Polish
    "oraz", "ale", "lecz", "więc", "zatem", "bo", "ponieważ", "żeby", "aby", "chociaż", "choć", "natomiast", "jednak", "który", "która", "które", "gdzie",
)

private val NEGATIONS = setOf(
    // English
    "not", "never", "no", "none", "nothing", "without", "only", "must", "always", "except",
    "don't", "doesn't", "didn't", "won't", "can't", "cannot", "shouldn't", "wouldn't", "couldn't", "isn't", "aren't", "wasn't", "weren't", "haven't", "hasn't",
    // Polish
    "nie", "nigdy", "żaden", "żadna", "żadne", "brak", "bez", "tylko", "wyłącznie", "musi", "muszą", "zawsze", "oprócz", "poza",
)

private val UNCERTAINTY = setOf(
    // English
    "probably", "maybe", "might", "may", "assumes", "assumed", "caveat", "warning", "breaking", "deprecated", "todo", "fixme",
    // Polish
    "prawdopodobnie", "może", "zakłada", "uwaga", "ostrzeżenie",
)

private val WRAP_PREPOSITIONS = setOf(
    // English
    "in", "into", "for", "with", "from", "on", "to", "by", "at", "about", "over", "under", "through", "across",
    // Polish
    "w", "we", "z", "ze", "na", "do", "dla", "przez", "od", "po", "przy", "nad", "pod", "przed", "między",
)
