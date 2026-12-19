package dev.myair.canvas

import dev.myair.claude.TraceEventKind
import dev.myair.claude.findTurnForEvent
import dev.myair.claude.groupTraceTurns
import dev.myair.claude.parseTraceTranscript
import dev.myair.claude.textIncludesQuote
import java.nio.file.Path

/** A `TraceQuote(session, event, quote, label?)` citation extracted from an OpenUI Lang document. */
data class TraceAnchor(
    val session: String,
    val event: Int,
    val quote: String,
) {
    val key: String get() = traceAnchorKey(session, event)
}

/** Deterministic lookup key for a trace quote, matching `canvas-web/src/trace/TraceQuote.tsx`. */
fun traceAnchorKey(session: String, event: Int): String = "$session#$event"

/** Result of verifying and resolving one [TraceAnchor] against a local Claude Code transcript. */
data class ResolvedTrace(
    val anchor: TraceAnchor,
    val ok: Boolean,
    val sessionTitle: String? = null,
    val turnIndex: Int? = null,
    val userPrompt: String? = null,
    val workSummary: String? = null,
    val workSteps: List<String> = emptyList(),
    val replyText: String? = null,
    val citedText: String? = null,
    val citedKind: String? = null,
    val error: String? = null,
)

/** Wire snippet pushed to the canvas page in `CanvasFrame.traces` for `TraceQuote`'s Trace Peek Drawer. */
data class CanvasTraceSnippet(
    val key: String,
    val session: String,
    val event: Int,
    val quote: String,
    val sessionTitle: String?,
    val turnIndex: Int?,
    val userPrompt: String?,
    val workSummary: String?,
    val workSteps: List<String>,
    val replyText: String?,
    val citedText: String?,
    val citedKind: String?,
    val error: String?,
)

/** Session lookup record passed to [resolveCanvasTraces] so the resolver stays pure and testable. */
data class TraceSessionLookup(val id: String, val title: String, val transcript: Path?)

/** Extracts every `TraceQuote(session, event, quote, label?)` call from [openui], deduplicated by [TraceAnchor.key]. */
fun extractCanvasTraces(openui: String): List<TraceAnchor> {
    val found = LinkedHashMap<String, TraceAnchor>()
    val regex = Regex("""\bTraceQuote\s*\(""")
    for (m in regex.findAll(openui)) {
        val args = parseSimpleCallArgs(openui, m.range.last + 1)
        val session = args.getOrNull(0)?.asQuotedString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        val event = args.getOrNull(1)?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: continue
        val quote = args.getOrNull(2)?.asQuotedString()?.takeIf { it.isNotBlank() } ?: continue
        val anchor = TraceAnchor(session, event, quote)
        found.putIfAbsent(anchor.key, anchor)
    }
    return found.values.toList()
}

/** Verifies every `TraceQuote` in [openui] against local transcripts. Pure I/O: call off the EDT. */
fun resolveCanvasTraces(
    openui: String,
    lookup: (sessionId: String) -> TraceSessionLookup?,
): List<ResolvedTrace> = extractCanvasTraces(openui).map { resolveCanvasTrace(it, lookup) }

/** Verifies one [anchor] against its session's transcript and builds its enclosing turn preview. */
fun resolveCanvasTrace(
    anchor: TraceAnchor,
    lookup: (sessionId: String) -> TraceSessionLookup?,
): ResolvedTrace {
    val info = lookup(anchor.session)
        ?: return ResolvedTrace(anchor, ok = false, error = "session '${anchor.session}' was not found")
    val transcript = info.transcript
        ?: return ResolvedTrace(anchor, ok = false, sessionTitle = info.title, error = "session '${info.id}' has no local transcript")
    val events = parseTraceTranscript(transcript)
    val target = events.getOrNull(anchor.event)
        ?: return ResolvedTrace(anchor, ok = false, sessionTitle = info.title, error = "event ${anchor.event} is out of range (session has ${events.size} events)")
    if (!textIncludesQuote(target.text, anchor.quote)) {
        return ResolvedTrace(
            anchor,
            ok = false,
            sessionTitle = info.title,
            citedText = target.text.take(400),
            citedKind = target.kind.name.lowercase(),
            error = "quote does not appear verbatim in event ${anchor.event} of session '${info.id}'",
        )
    }
    val turns = groupTraceTurns(events)
    val turn = findTurnForEvent(turns, target.index)
    val workSteps = turn?.workEvents.orEmpty().map { e ->
        if (e.thinking) "Thinking: ${e.text.take(120)}" else e.text.take(160)
    }
    val workSummary = if (workSteps.isEmpty()) null else "Worked · ${workSteps.size} ${if (workSteps.size == 1) "step" else "steps"}"
    val replyText = turn?.assistantEvents.orEmpty().joinToString("\n\n") { it.text }.takeIf { it.isNotEmpty() }
    return ResolvedTrace(
        anchor = anchor,
        ok = true,
        sessionTitle = info.title,
        turnIndex = turn?.turnIndex,
        userPrompt = turn?.userEvent?.text,
        workSummary = workSummary,
        workSteps = workSteps,
        replyText = replyText,
        citedText = target.text,
        citedKind = target.kind.name.lowercase(),
    )
}

/** Converts resolved traces into wire [CanvasTraceSnippet]s keyed by [TraceAnchor.key]. */
fun traceSnippetsOf(resolved: List<ResolvedTrace>): Map<String, CanvasTraceSnippet> =
    resolved.associate { r ->
        r.anchor.key to CanvasTraceSnippet(
            key = r.anchor.key,
            session = r.anchor.session,
            event = r.anchor.event,
            quote = r.anchor.quote,
            sessionTitle = r.sessionTitle,
            turnIndex = r.turnIndex,
            userPrompt = r.userPrompt,
            workSummary = r.workSummary,
            workSteps = r.workSteps,
            replyText = r.replyText,
            citedText = r.citedText,
            citedKind = r.citedKind,
            error = r.error,
        )
    }

private fun parseSimpleCallArgs(src: String, start: Int): List<String> {
    val args = ArrayList<String>()
    val cur = StringBuilder()
    var i = start
    var depth = 0
    while (i < src.length) {
        val c = src[i]
        when {
            c == '"' || c == '\'' -> {
                val q = c
                cur.append(src[i++])
                while (i < src.length) {
                    val ch = src[i++]
                    cur.append(ch)
                    if (ch == '\\' && i < src.length) cur.append(src[i++])
                    else if (ch == q) break
                }
            }
            c == '(' || c == '[' || c == '{' -> { depth++; cur.append(c); i++ }
            c == ')' && depth == 0 -> {
                args += cur.toString().trim()
                break
            }
            c == ')' || c == ']' || c == '}' -> { depth--; cur.append(c); i++ }
            c == ',' && depth == 0 -> {
                args += cur.toString().trim()
                cur.clear()
                i++
            }
            else -> { cur.append(c); i++ }
        }
    }
    return args
}

private fun String.asQuotedString(): String? {
    val s = trim()
    if (s.length < 2) return null
    val q = s.first()
    if ((q != '"' && q != '\'') || s.last() != q) return null
    val out = StringBuilder()
    var i = 1
    while (i < s.length - 1) {
        val c = s[i++]
        if (c == '\\' && i < s.length - 1) {
            when (val esc = s[i++]) {
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                else -> out.append(esc)
            }
        } else {
            out.append(c)
        }
    }
    return out.toString()
}
