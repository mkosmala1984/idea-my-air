package dev.myair.sessionview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import dev.myair.store.OnProblem
import java.nio.file.Path

/** One line of a transcript as a node of its tree. [opens] is one a rewind can go back to before: a prompt, a wake, a compaction. */
private class Node(val uuid: String, val parent: String?, val logicalParent: String?, val boundary: Boolean, val opens: Boolean)

/**
 * The lines of a transcript that a rewind left behind. claude never deletes them: the message sent after a rewind has the
 * line before the rewound one as its parent. What is on no path from the last line is not yet abandoned, as the results
 * of parallel tools and what hooks and skills add are leaves too; only a message off that path is, with all that follows it.
 */
internal fun rewoundLines(file: Path, onProblem: OnProblem): Set<String> {
    val nodes = ArrayList<Node>()
    val index = HashMap<String, Int>()
    ClaudeSessionScanner.forEachCompleteLine(file, 0) { text ->
        if ("\"parentUuid\"" !in text) return@forEachCompleteLine
        try {
            val node = node(JsonParser.parseString(text).asJsonObject) ?: return@forEachCompleteLine
            if (index.putIfAbsent(node.uuid, nodes.size) == null) nodes += node
        } catch (_: RuntimeException) {
            // SessionThread reads the line too and reports it.
        }
    }
    fun parent(i: Int): Int? = nodes[i].parent?.let(index::get)?.takeIf { it < i }

    val active = BooleanArray(nodes.size)
    var at: Int? = nodes.lastIndex.takeIf { it >= 0 }
    while (at != null) {
        active[at] = true
        val node = nodes[at]
        val next = when {
            // A boundary starts a new tree; the line it names may have been written after it, when part of the talk was kept.
            node.boundary -> node.logicalParent?.let(index::get)?.takeIf { it < at!! } ?: (at - 1).takeIf { it >= 0 }
            else -> parent(at)
        }
        if (next == null && !node.boundary && node.parent != null) {
            onProblem("cannot follow $file: rewound messages may be shown", IllegalStateException("line ${node.uuid} has the unknown parent ${node.parent}"))
            return emptySet()
        }
        at = next
    }
    val left = BooleanArray(nodes.size)
    for (i in nodes.indices) if (!active[i]) left[i] = nodes[i].opens || parent(i)?.let { left[it] } == true
    return nodes.indices.filter { left[it] }.mapTo(HashSet()) { nodes[it].uuid }
}

private fun node(line: JsonObject): Node? {
    val uuid = line.string("uuid") ?: return null
    if (line.flag("isSidechain")) return null
    val boundary = line.string("type") == "system" && line.string("subtype") == "compact_boundary"
    return Node(uuid, line.string("parentUuid"), line.string("logicalParentUuid"), boundary, boundary || opensTurn(line))
}

private fun opensTurn(line: JsonObject): Boolean = when (line.string("type")) {
    "attachment" -> line.obj("attachment")?.string("type") == "queued_command"
    "user" -> UserText.isTyped(line) || wakeOf(line) != null || !line.flag("isMeta") && !line.flag("isCompactSummary") &&
        line.obj("message")?.get("content")?.let(UserText::ofContent) is UserText.Typed
    else -> false
}
