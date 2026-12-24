package dev.myair.sessioninput

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.util.diff.Diff
import com.intellij.util.diff.FilesTooBigForDiffException
import dev.myair.sessionview.PermissionRequest

/** What a request for a permission shows: [title] says what claude wants, [body] exactly what would happen, [notes] what else is known. */
data class PermissionText(val title: String, val body: Body, val notes: List<String>) {
    sealed interface Body {
        val text: String
    }

    /** A command, an input, a plan. */
    data class Plain(override val text: String, val mono: Boolean = true) : Body

    /** The lines of a diff, each with its leading ` `, `+` or `-`; one beginning with `@` separates parts. */
    data class FileDiff(val file: String, val lines: List<String>) : Body {
        override val text get() = lines.joinToString("\n")
    }
}

private val EDITS = setOf("Edit", "MultiEdit", "Write")

/** The file [request] would change, whose content [permissionText] wants; null for any other tool. */
fun changedFile(request: PermissionRequest): String? = if (request.tool in EDITS) request.input.text("file_path") else null

/** [current] is what the [changedFile] holds now, null when it does not exist. */
fun permissionText(request: PermissionRequest, current: String?): PermissionText {
    val input = request.input
    val who = if (request.agentId == null) "Claude" else "A subagent"
    val file = changedFile(request)
    val name = (file ?: input.text("file_path"))?.substringAfterLast('/')?.substringAfterLast('\\')
    val command = input.text("command")
    val plan = input.text("plan")
    val shown = HashSet<String>()
    fun show(key: String, value: String) = value.also { shown += key }
    val mcp = Regex("mcp__(.+?)__(.+)").matchEntire(request.tool)
    val change = if (file == null) null else fileChange(input, current)
    val (title, body) = when {
        change != null -> {
            shown += listOf("file_path", "content", "old_string", "new_string", "edits")
            if (input["replace_all"]?.toString() == "false") shown += "replace_all"
            val verb = if (current != null) "edit" else "create"
            "$who wants to $verb $name" to PermissionText.FileDiff(file!!, change)
        }
        command != null && request.tool in setOf("Bash", "PowerShell") ->
            "$who wants to run a ${request.tool} command" to PermissionText.Plain(show("command", command))
        plan != null && request.tool == "ExitPlanMode" -> "$who has a plan and asks to start on it" to PermissionText.Plain(show("plan", plan), mono = false)
        else -> {
            val title = if (mcp == null) "$who wants to use ${request.tool}" else "$who wants to use ${mcp.groupValues[2]} of ${mcp.groupValues[1]}"
            shown += input.keySet()
            title to PermissionText.Plain(input.entrySet().joinToString("\n") { (key, value) -> "$key: ${plain(value)}" }.ifEmpty { "No input" })
        }
    }
    // Whatever the body leaves out is told, such as a command's request to run outside the sandbox.
    val rest = input.entrySet().filter { it.key !in shown && it.key != "description" }.map { (key, value) -> "$key: ${plain(value)}" }
    val described = listOfNotNull(input.text("description").takeIf { "description" !in shown }, request.reason)
    return PermissionText(title, body, (described + rest).filter { it.isNotBlank() })
}

private fun JsonObject.text(name: String): String? = this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private val PRETTY = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

private fun plain(value: JsonElement): String = if (value.isJsonPrimitive) value.asString else PRETTY.toJson(value)

private data class Replacement(val old: String, val new: String, val all: Boolean)

/** The diff [input] of an edit or a write makes of [current]; null for an input that is neither. */
private fun fileChange(input: JsonObject, current: String?): List<String>? {
    val before = current.orEmpty().replace("\r\n", "\n")
    input.text("content")?.let { return diff(before, it.replace("\r\n", "\n")) }
    val edits = input["edits"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asJsonObject } ?: listOf(input)
    val replacements = edits.map { edit ->
        val flag = edit["replace_all"]?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        Replacement(edit.text("old_string") ?: return null, edit.text("new_string") ?: return null, flag)
    }
    var after = before
    for (r in replacements) {
        // Text the file does not hold: the edit would fail, but what it asks for is shown all the same.
        if (r.old.isNotEmpty() && r.old !in after) return replacements.flatMap { diff(it.old, it.new) }
        after = when {
            r.old.isEmpty() -> r.new
            r.all -> after.replace(r.old, r.new)
            else -> after.replaceFirst(r.old, r.new)
        }
    }
    return diff(before, after)
}

private const val CONTEXT = 3

/** The changed lines between [old] and [new] with [CONTEXT] lines around them. */
internal fun diff(old: String, new: String): List<String> {
    val before = lines(old)
    val after = lines(new)
    val first = try {
        Diff.buildChanges(before.toTypedArray(), after.toTypedArray())
    } catch (_: FilesTooBigForDiffException) {
        return before.map { "-$it" } + after.map { "+$it" }
    }
    val changes = generateSequence(first) { it.link }.toList()
    val result = ArrayList<String>()
    var shown = 0
    for ((i, change) in changes.withIndex()) {
        val from = maxOf(shown, change.line0 - CONTEXT)
        if (from > shown || i == 0 && from > 0) result += "@@ line ${from + 1} @@"
        for (line in from until change.line0) result += " ${before[line]}"
        for (line in change.line0 until change.line0 + change.deleted) result += "-${before[line]}"
        for (line in change.line1 until change.line1 + change.inserted) result += "+${after[line]}"
        shown = change.line0 + change.deleted
        val next = changes.getOrNull(i + 1)?.line0 ?: before.size
        val until = minOf(shown + CONTEXT, next)
        for (line in shown until until) result += " ${before[line]}"
        shown = until
    }
    return result
}

/** A line break at the end begins no line of its own. */
private fun lines(text: String) = if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split('\n')

/** The permission modes the composer offers, by the name claude knows them. */
val PERMISSION_MODES = linkedMapOf(
    "default" to "Ask", "acceptEdits" to "Accept edits", "plan" to "Plan", "auto" to "Auto", "dontAsk" to "Deny unless allowed",
)

fun modeLabel(mode: String) = PERMISSION_MODES[mode] ?: if (mode == "bypassPermissions") "Bypass permissions" else mode

/**
 * What allowing a request together with [suggestion], a change of the permissions as claude words it, means in plain words.
 * One this build cannot put into words is given as claude sent it, so nobody allows what they were not told.
 */
fun suggestionText(suggestion: JsonObject): String = plainSuggestion(suggestion) ?: "Allow and apply $suggestion"

private fun plainSuggestion(suggestion: JsonObject): String? {
    val destination = suggestion.text("destination")
    val where = when (destination) {
        "session" -> "for this session"
        "localSettings" -> "in this project"
        "projectSettings" -> "in this project for everyone"
        "userSettings" -> "in all projects"
        else -> return null
    }
    val allow = if (destination == "session") "Allow" else "Always allow"
    return when (suggestion.text("type")) {
        "setMode" -> when (val mode = suggestion.text("mode")) {
            null -> null
            "acceptEdits" -> "$allow all edits $where"
            else -> "Allow and switch to \"${modeLabel(mode)}\" mode $where"
        }
        "addDirectories" -> suggestion["directories"]?.asJsonArray?.joinToString(", ") { it.asString }?.let { "$allow access to $it $where" }
        "addRules" -> {
            if (suggestion.text("behavior") != "allow") return null
            val rules = suggestion["rules"]?.asJsonArray?.map { rule(it.asJsonObject) ?: return null } ?: return null
            if (rules.isEmpty()) null else "$allow ${rules.joinToString(", ")} $where"
        }
        else -> null
    }
}

private fun rule(rule: JsonObject): String? {
    val tool = rule.text("toolName") ?: return null
    val content = rule.text("ruleContent") ?: return "every use of $tool"
    return when (tool) {
        "Bash", "PowerShell" -> content
        "Read" -> "reading ${path(content)}"
        "Edit" -> "editing ${path(content)}"
        else -> if (tool == "WebFetch" && content.startsWith("domain:")) "pages of ${content.removePrefix("domain:")}" else "$tool $content"
    }
}

/** Claude writes the drive of an absolute path as a directory: `//c/work/` followed by a pattern. */
private fun path(pattern: String) = Regex("^//([a-zA-Z])/").replace(pattern) { "${it.groupValues[1].uppercase()}:/" }

/** What claude reads when a tool is refused. Without a reason it is told not to look for a way round. */
fun denialText(reason: String): String =
    if (reason.isBlank()) "The user denied this. Do not try to do the same another way; ask how to go on if you cannot without it."
    else "The user denied this and said: ${reason.trim()}"

const val UNANSWERED = "The user closed the questions without an answer. Go on without it, or wait for their next message."
