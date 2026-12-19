package dev.myair.canvas

import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes

/** Which side of a file a canvas code anchor points to. */
enum class SourceSide(val wire: String) {
    HEAD("head"),
    BASE("base"),
    DIFF("diff"),
    ;

    companion object {
        fun parse(value: String?): SourceSide? = when (value) {
            null -> HEAD
            "head" -> HEAD
            "base" -> BASE
            "diff" -> DIFF
            else -> null
        }
    }
}

/**
 * A source code reference found in an OpenUI Lang document: `CodePeek(...)`, `FileRef(...)`, `@OpenFile(...)`, or a
 * board element's `ref` object. Lines are 1-based inclusive.
 */
data class SourceAnchor(
    val path: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val side: SourceSide = SourceSide.HEAD,
    val symbol: String? = null,
    val kind: Kind = Kind.REF,
) {
    enum class Kind { PEEK, REF }

    val key: String get() = sourceAnchorKey(path, startLine, endLine, side, symbol)
}

/**
 * Deterministic key for a source anchor, shared with `canvas-web/src/code/anchor.ts` (`sourceAnchorKey`) so the page
 * looks up snippets and stale flags by the exact key the plugin computes.
 */
fun sourceAnchorKey(
    path: String,
    startLine: Int? = null,
    endLine: Int? = null,
    side: SourceSide = SourceSide.HEAD,
    symbol: String? = null,
): String = buildString {
    append(side.wire).append(':').append(path)
    if (startLine != null) {
        append(':').append(startLine)
        if (endLine != null && endLine != startLine) append('-').append(endLine)
    }
    if (!symbol.isNullOrBlank()) append('#').append(symbol)
}

/** Maximum number of lines a single `CodePeek` returns to the webview. */
const val MAX_PEEK_LINES = 120

/** Default window size when `CodePeek` gives [SourceAnchor.startLine] without [SourceAnchor.endLine]. */
const val DEFAULT_PEEK_WINDOW = 40

/** Outcome of resolving one [SourceAnchor] against the canvas roots (and git merge-base when `side == BASE`). */
data class ResolvedSource(
    val anchor: SourceAnchor,
    val ok: Boolean,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val totalLines: Int? = null,
    val firstLine: String? = null,
    val lastLine: String? = null,
    val lines: List<String>? = null,
    val hash: String? = null,
    val stale: Boolean = false,
    val error: String? = null,
)

/** Wire snippet pushed to the canvas page inside `CanvasFrame.snippets` for `CodePeek`. */
data class CanvasSnippet(
    val key: String,
    val path: String,
    val side: String,
    val startLine: Int?,
    val endLine: Int?,
    val totalLines: Int?,
    val lines: List<String>?,
    val stale: Boolean,
    val error: String?,
)

/**
 * Resolves [path] against the first of [roots] when relative, normalized lexically (`..` resolved, symlinks not
 * followed); returns null when outside every root, not a valid path, or [roots] is empty.
 */
fun resolveCanvasPath(path: String, roots: List<Path>): Path? {
    val bases = roots.map { it.toAbsolutePath().normalize() }
    val base = bases.firstOrNull() ?: return null
    val given = try {
        Path.of(path)
    } catch (_: InvalidPathException) {
        return null
    }
    val target = (if (given.isAbsolute) given else base.resolve(given)).normalize()
    return target.takeIf { t -> t.isAbsolute && bases.any(t::startsWith) }
}

/** Resolves all extracted source anchors of [openui] against [roots]. Pure I/O: call off the EDT. */
fun resolveCanvasSources(
    openui: String,
    roots: List<Path>,
    expectedHashes: Map<String, String> = emptyMap(),
    readBase: ((root: Path, relativePath: String) -> ByteArray?)? = null,
): List<ResolvedSource> = extractCanvasSources(openui).map { anchor ->
    resolveCanvasSource(anchor, roots, expectedHashes[anchor.key], readBase)
}

/** Resolves one [anchor] against [roots], checking bounds and computing its content hash and quote lines. */
fun resolveCanvasSource(
    anchor: SourceAnchor,
    roots: List<Path>,
    expectedHash: String? = null,
    readBase: ((root: Path, relativePath: String) -> ByteArray?)? = null,
): ResolvedSource {
    if (roots.isEmpty()) return ResolvedSource(anchor, ok = false, error = "the canvas has no working directory")
    val target = resolveCanvasPath(anchor.path, roots)
        ?: return ResolvedSource(anchor, ok = false, error = "path '${anchor.path}' lies outside the canvas directory")
    val bytes = when (anchor.side) {
        SourceSide.BASE -> {
            val baseRoot = roots.map { it.toAbsolutePath().normalize() }.firstOrNull { target.startsWith(it) }
                ?: return ResolvedSource(anchor, ok = false, error = "path '${anchor.path}' lies outside the canvas directory")
            val rel = baseRoot.relativize(target).toString().replace('\\', '/')
            if (readBase == null) return ResolvedSource(anchor, ok = false, error = "base revision is unavailable for '${anchor.path}'")
            readBase(baseRoot, rel) ?: return ResolvedSource(anchor, ok = false, error = "file '${anchor.path}' was not found in the base revision")
        }
        SourceSide.HEAD, SourceSide.DIFF -> {
            if (!target.exists() || target.isDirectory()) return ResolvedSource(anchor, ok = false, error = "file '${anchor.path}' does not exist")
            runCatching { target.readBytes() }.getOrElse { return ResolvedSource(anchor, ok = false, error = "cannot read '${anchor.path}': ${it.message}") }
        }
    }
    if ((0 until minOf(bytes.size, 8000)).any { bytes[it] == 0.toByte() }) {
        return ResolvedSource(anchor, ok = false, error = "'${anchor.path}' is a binary file")
    }
    val text = bytes.toString(Charsets.UTF_8)
    val allLines = splitSourceLines(text)
    val total = allLines.size
    if (total == 0) {
        if (anchor.startLine != null || anchor.endLine != null) {
            return ResolvedSource(anchor, ok = false, totalLines = 0, error = "'${anchor.path}' is empty")
        }
        val hash = snippetHash(emptyList())
        return ResolvedSource(
            anchor = anchor,
            ok = true,
            startLine = 1,
            endLine = 0,
            totalLines = 0,
            firstLine = "",
            lastLine = "",
            lines = if (anchor.kind == SourceAnchor.Kind.PEEK) emptyList() else null,
            hash = hash,
            stale = expectedHash != null && expectedHash != hash,
        )
    }

    val start = anchor.startLine ?: 1
    if (start < 1 || start > total) {
        return ResolvedSource(anchor, ok = false, totalLines = total, error = "line $start exceeds '${anchor.path}' length ($total lines)")
    }
    val requestedEnd = anchor.endLine
    if (requestedEnd != null) {
        if (requestedEnd < start) {
            return ResolvedSource(anchor, ok = false, totalLines = total, error = "endLine $requestedEnd is before startLine $start")
        }
        if (requestedEnd > total) {
            return ResolvedSource(anchor, ok = false, totalLines = total, error = "endLine $requestedEnd exceeds '${anchor.path}' length ($total lines)")
        }
    }
    val end = when {
        requestedEnd != null -> minOf(requestedEnd, start + MAX_PEEK_LINES - 1)
        anchor.kind == SourceAnchor.Kind.PEEK && anchor.startLine != null -> minOf(total, start + DEFAULT_PEEK_WINDOW - 1)
        anchor.kind == SourceAnchor.Kind.PEEK -> minOf(total, MAX_PEEK_LINES)
        anchor.startLine != null -> start
        else -> minOf(total, MAX_PEEK_LINES)
    }
    val slice = allLines.subList(start - 1, end)
    val hash = snippetHash(slice)
    return ResolvedSource(
        anchor = anchor,
        ok = true,
        startLine = start,
        endLine = end,
        totalLines = total,
        firstLine = slice.firstOrNull(),
        lastLine = slice.lastOrNull(),
        lines = if (anchor.kind == SourceAnchor.Kind.PEEK) slice else null,
        hash = hash,
        stale = expectedHash != null && expectedHash != hash,
    )
}

/** Content hashes of every successfully resolved source, keyed by [SourceAnchor.key], for storing on a frame. */
fun sourceHashesOf(resolved: List<ResolvedSource>): Map<String, String> =
    resolved.filter { it.ok && it.hash != null }.associate { it.anchor.key to it.hash!! }

/** Wire snippets for every `CodePeek` anchor in [resolved], keyed by [SourceAnchor.key]. */
fun snippetsOf(resolved: List<ResolvedSource>): Map<String, CanvasSnippet> =
    resolved.filter { it.anchor.kind == SourceAnchor.Kind.PEEK }.associate { r ->
        r.anchor.key to CanvasSnippet(
            key = r.anchor.key,
            path = r.anchor.path,
            side = r.anchor.side.wire,
            startLine = r.startLine,
            endLine = r.endLine,
            totalLines = r.totalLines,
            lines = r.lines,
            stale = r.stale,
            error = r.error,
        )
    }

private fun splitSourceLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val raw = text.replace("\r\n", "\n").replace('\r', '\n')
    val lines = raw.split('\n')
    return if (raw.endsWith('\n')) lines.dropLast(1) else lines
}

private fun snippetHash(lines: List<String>): String =
    MessageDigest.getInstance("SHA-256")
        .digest(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
        .take(6)
        .joinToString("") { "%02x".format(it) }

// --- Pure OpenUI Lang literal extractor for source anchors ---

private sealed interface Expr {
    data class Str(val value: String) : Expr
    data class Num(val value: Double) : Expr
    data class Bool(val value: Boolean) : Expr
    data object Null : Expr
    data class Ident(val name: String) : Expr
    data class Call(val name: String, val args: List<Expr>) : Expr
    data class Obj(val fields: Map<String, Expr>) : Expr
    data class Arr(val items: List<Expr>) : Expr
    data object Other : Expr
}

/**
 * Extracts every `CodePeek`, `FileRef`, `@OpenFile`, and board element `ref` source anchor from [openui].
 * Deduplicates by [SourceAnchor.key], preferring [SourceAnchor.Kind.PEEK] when an anchor is both peeked and referenced.
 */
fun extractCanvasSources(openui: String): List<SourceAnchor> {
    val parsed = OpenUiExprScanner(openui).scanAll()
    val bindings = HashMap<String, Expr>()
    for ((name, expr) in parsed.bindings) bindings[name] = expr
    val found = LinkedHashMap<String, SourceAnchor>()

    fun record(anchor: SourceAnchor?) {
        if (anchor == null || anchor.path.isBlank()) return
        val existing = found[anchor.key]
        if (existing == null || (existing.kind == SourceAnchor.Kind.REF && anchor.kind == SourceAnchor.Kind.PEEK)) {
            found[anchor.key] = anchor
        }
    }

    fun deref(expr: Expr?): Expr? = when (expr) {
        is Expr.Ident -> bindings[expr.name] ?: expr
        else -> expr
    }

    fun strOf(expr: Expr?): String? = (deref(expr) as? Expr.Str)?.value?.takeIf { it.isNotBlank() }
    fun intOf(expr: Expr?): Int? = (deref(expr) as? Expr.Num)?.value?.takeIf { it >= 1 && it == kotlin.math.floor(it) && it <= Int.MAX_VALUE }?.toInt()

    fun anchorFromObj(obj: Expr.Obj, kind: SourceAnchor.Kind = SourceAnchor.Kind.REF): SourceAnchor? {
        val path = strOf(obj.fields["path"]) ?: return null
        val side = SourceSide.parse(strOf(obj.fields["side"])) ?: return null
        val start = intOf(obj.fields["line"] ?: obj.fields["startLine"])
        val end = intOf(obj.fields["endLine"])
        val symbol = strOf(obj.fields["symbol"])
        return SourceAnchor(path, start, end, side, symbol, kind)
    }

    /** Recursively collects `ref` / `callSite` source objects nested inside a diagram component's structured props. */
    fun collectNestedRefs(expr: Expr?, peekRef: Boolean) {
        when (val d = deref(expr)) {
            is Expr.Arr -> d.items.forEach { collectNestedRefs(it, peekRef) }
            is Expr.Obj -> {
                val refObj = deref(d.fields["ref"]) as? Expr.Obj
                if (refObj != null) record(anchorFromObj(refObj, if (peekRef) SourceAnchor.Kind.PEEK else SourceAnchor.Kind.REF))
                val callSiteObj = deref(d.fields["callSite"]) as? Expr.Obj
                if (callSiteObj != null) record(anchorFromObj(callSiteObj, SourceAnchor.Kind.REF))
                for ((k, v) in d.fields) {
                    if (k != "ref" && k != "callSite") collectNestedRefs(v, peekRef)
                }
            }
            else -> {}
        }
    }

    fun walk(expr: Expr) {
        when (expr) {
            is Expr.Call -> {
                when (expr.name) {
                    // CodePeek(path, startLine?, endLine?, side?, title?, symbol?)
                    "CodePeek" -> {
                        val path = strOf(expr.args.getOrNull(0))
                        val side = SourceSide.parse(strOf(expr.args.getOrNull(3)))
                        if (path != null && side != null) {
                            record(
                                SourceAnchor(
                                    path = path,
                                    startLine = intOf(expr.args.getOrNull(1)),
                                    endLine = intOf(expr.args.getOrNull(2)),
                                    side = side,
                                    symbol = strOf(expr.args.getOrNull(5)),
                                    kind = SourceAnchor.Kind.PEEK,
                                ),
                            )
                        }
                    }
                    // FileRef(path, line?, label?, endLine?, side?, symbol?)
                    "FileRef" -> {
                        val path = strOf(expr.args.getOrNull(0))
                        val side = SourceSide.parse(strOf(expr.args.getOrNull(4)))
                        if (path != null && side != null) {
                            record(
                                SourceAnchor(
                                    path = path,
                                    startLine = intOf(expr.args.getOrNull(1)),
                                    endLine = intOf(expr.args.getOrNull(3)),
                                    side = side,
                                    symbol = strOf(expr.args.getOrNull(5)),
                                    kind = SourceAnchor.Kind.REF,
                                ),
                            )
                        }
                    }
                    // @OpenFile(path, line?, endLine?, side?, symbol?)
                    "@OpenFile" -> {
                        val path = strOf(expr.args.getOrNull(0))
                        val side = SourceSide.parse(strOf(expr.args.getOrNull(3)))
                        if (path != null && side != null) {
                            record(
                                SourceAnchor(
                                    path = path,
                                    startLine = intOf(expr.args.getOrNull(1)),
                                    endLine = intOf(expr.args.getOrNull(2)),
                                    side = side,
                                    symbol = strOf(expr.args.getOrNull(4)),
                                    kind = SourceAnchor.Kind.REF,
                                ),
                            )
                        }
                    }
                    // Board elements: Shape(kind, label, box?, children?, layout?, gap?, columns?, ref?)
                    // Note(text, box?, color?, ref?), Frame(title, box?, content, ref?), Edge(from, to, label?, route?, arrow?, ref?)
                    "Shape", "Note", "Frame", "Edge" -> {
                        val refIndex = when (expr.name) {
                            "Shape" -> 7
                            "Note", "Frame" -> 3
                            "Edge" -> 5
                            else -> -1
                        }
                        val refExpr = deref(expr.args.getOrNull(refIndex))
                        if (refExpr is Expr.Obj) record(anchorFromObj(refExpr))
                    }
                    // SequenceDiagram(actors, steps, title?): step.ref loads live CodePeek snippets in GuidedTourPanel.
                    "SequenceDiagram" -> collectNestedRefs(expr.args.getOrNull(1), peekRef = true)
                    // CallStackDiff(frames, title?): frame.ref and frame.callSite verified in sources.
                    "CallStackDiff" -> collectNestedRefs(expr.args.getOrNull(0), peekRef = false)
                    // DatabaseLens(stores, actors?, cases?, title?): collection.ref and operation.ref verified in sources.
                    "DatabaseLens" -> {
                        collectNestedRefs(expr.args.getOrNull(0), peekRef = false)
                        collectNestedRefs(expr.args.getOrNull(2), peekRef = false)
                    }
                    // FlowTour(nodes, edges, steps, ...): step.ref loads live CodePeek; node.ref and edge.ref verified in sources.
                    "FlowTour" -> {
                        collectNestedRefs(expr.args.getOrNull(0), peekRef = false)
                        collectNestedRefs(expr.args.getOrNull(1), peekRef = false)
                        collectNestedRefs(expr.args.getOrNull(2), peekRef = true)
                    }
                }
                expr.args.forEach(::walk)
            }
            is Expr.Arr -> expr.items.forEach(::walk)
            is Expr.Obj -> expr.fields.values.forEach(::walk)
            else -> {}
        }
    }

    parsed.expressions.forEach(::walk)
    return found.values.toList()
}

private class ScanResult(val bindings: List<Pair<String, Expr>>, val expressions: List<Expr>)

private class OpenUiExprScanner(private val src: String) {
    private var i = 0
    private val n = src.length

    fun scanAll(): ScanResult {
        val bindings = ArrayList<Pair<String, Expr>>()
        val expressions = ArrayList<Expr>()
        while (true) {
            skipSpaceAndComments()
            if (i >= n) break
            val save = i
            val ident = readIdentOrNull()
            if (ident != null) {
                skipInlineSpace()
                if (i < n && src[i] == '=' && (i + 1 >= n || src[i + 1] != '=')) {
                    i++
                    val expr = parseExpr()
                    bindings += ident to expr
                    expressions += expr
                    continue
                }
            }
            i = save
            val expr = parseExpr()
            if (expr != Expr.Other) {
                expressions += expr
            } else if (i < n) {
                i++
            }
        }
        return ScanResult(bindings, expressions)
    }

    private fun parseExpr(): Expr {
        skipSpaceAndComments()
        if (i >= n) return Expr.Other
        val c = src[i]
        return when {
            c == '"' || c == '\'' -> Expr.Str(readString())
            c == '[' -> parseArray()
            c == '{' -> parseObject()
            c == '@' -> {
                val name = readAtName()
                skipInlineSpace()
                if (i < n && src[i] == '(') Expr.Call(name, parseArgList()) else Expr.Ident(name)
            }
            c == '-' && i + 1 < n && src[i + 1] in '0'..'9' -> Expr.Num(readNumber())
            c in '0'..'9' -> Expr.Num(readNumber())
            isIdentStart(c) -> {
                val word = readIdentOrNull()!!
                skipInlineSpace()
                if (i < n && src[i] == '(') {
                    Expr.Call(word, parseArgList())
                } else when (word) {
                    "null" -> Expr.Null
                    "true" -> Expr.Bool(true)
                    "false" -> Expr.Bool(false)
                    else -> Expr.Ident(word)
                }
            }
            else -> Expr.Other
        }
    }

    private fun parseArgList(): List<Expr> {
        val args = ArrayList<Expr>()
        if (i < n && src[i] == '(') i++
        while (true) {
            skipSpaceAndComments()
            if (i >= n) break
            if (src[i] == ')') {
                i++
                break
            }
            val start = i
            args += parseExpr()
            // Skip any trailing binary/ternary tokens up to ',' or ')' at this depth.
            skipUntilDelimiter(')')
            if (i < n && src[i] == ',') {
                i++
            } else if (i < n && src[i] == ')') {
                i++
                break
            } else if (i == start) {
                i++
            }
        }
        return args
    }

    private fun parseArray(): Expr.Arr {
        val items = ArrayList<Expr>()
        if (i < n && src[i] == '[') i++
        while (true) {
            skipSpaceAndComments()
            if (i >= n) break
            if (src[i] == ']') {
                i++
                break
            }
            val start = i
            items += parseExpr()
            skipUntilDelimiter(']')
            if (i < n && src[i] == ',') {
                i++
            } else if (i < n && src[i] == ']') {
                i++
                break
            } else if (i == start) {
                i++
            }
        }
        return Expr.Arr(items)
    }

    private fun parseObject(): Expr.Obj {
        val fields = LinkedHashMap<String, Expr>()
        if (i < n && src[i] == '{') i++
        while (true) {
            skipSpaceAndComments()
            if (i >= n) break
            if (src[i] == '}') {
                i++
                break
            }
            val start = i
            val key = when {
                src[i] == '"' || src[i] == '\'' -> readString()
                isIdentStart(src[i]) -> readIdentOrNull()
                else -> null
            }
            skipSpaceAndComments()
            if (key != null && i < n && src[i] == ':') {
                i++
                fields[key] = parseExpr()
            }
            skipUntilDelimiter('}')
            if (i < n && src[i] == ',') {
                i++
            } else if (i < n && src[i] == '}') {
                i++
                break
            } else if (i == start) {
                i++
            }
        }
        return Expr.Obj(fields)
    }

    private fun skipUntilDelimiter(close: Char) {
        var depth = 0
        while (i < n) {
            skipSpaceAndComments()
            if (i >= n) break
            val c = src[i]
            when {
                c == '"' || c == '\'' -> readString()
                c == '(' || c == '[' || c == '{' -> { depth++; i++ }
                c == ')' || c == ']' || c == '}' -> {
                    if (depth == 0 && c == close) return
                    if (depth == 0) return
                    depth--
                    i++
                }
                c == ',' && depth == 0 -> return
                else -> i++
            }
        }
    }

    private fun skipSpaceAndComments() {
        while (i < n) {
            val c = src[i]
            when {
                c == ' ' || c == '\t' || c == '\r' || c == '\n' -> i++
                c == '#' || (c == '/' && i + 1 < n && src[i + 1] == '/') -> while (i < n && src[i] != '\n') i++
                else -> return
            }
        }
    }

    private fun skipInlineSpace() {
        while (i < n && (src[i] == ' ' || src[i] == '\t')) i++
    }

    private fun readString(): String {
        val quote = src[i++]
        val out = StringBuilder()
        while (i < n) {
            val c = src[i++]
            if (c == '\\' && i < n) {
                when (val esc = src[i++]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    '\\', '"', '\'' -> out.append(esc)
                    else -> out.append(esc)
                }
            } else if (c == quote) {
                break
            } else {
                out.append(c)
            }
        }
        return out.toString()
    }

    private fun readNumber(): Double {
        val start = i
        if (i < n && src[i] == '-') i++
        while (i < n && src[i] in '0'..'9') i++
        if (i < n && src[i] == '.' && i + 1 < n && src[i + 1] in '0'..'9') {
            i++
            while (i < n && src[i] in '0'..'9') i++
        }
        return src.substring(start, i).toDoubleOrNull() ?: Double.NaN
    }

    private fun readAtName(): String {
        val start = i++
        while (i < n && isIdentPart(src[i])) i++
        return src.substring(start, i)
    }

    private fun readIdentOrNull(): String? {
        if (i >= n || !isIdentStart(src[i])) return null
        val start = i++
        while (i < n && isIdentPart(src[i])) i++
        return src.substring(start, i)
    }

    private fun isIdentStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c == '$'
    private fun isIdentPart(c: Char) = isIdentStart(c) || c in '0'..'9'
}
