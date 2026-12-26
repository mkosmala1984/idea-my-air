package dev.myair.sessioninput

import dev.myair.prompt.mention
import dev.myair.sessionview.SlashCommand

/** What is being typed at the caret and can be completed: [query] is what stands for it, [start] until [end] what a choice replaces. */
sealed interface CompletionToken {
    val query: String
    val start: Int
    val end: Int

    /** The `/command` a message begins with. */
    data class Command(override val query: String, override val end: Int) : CompletionToken {
        override val start get() = 0
    }

    /** An `@path` anywhere in it. */
    data class File(override val query: String, override val start: Int, override val end: Int) : CompletionToken
}

fun completionToken(text: String, caret: Int): CompletionToken? {
    val start = text.lastIndexOfAny(charArrayOf(' ', '\t', '\n'), caret - 1).let { if (caret == 0) 0 else it + 1 }
    if (start == caret) return null
    val end = (caret until text.length).firstOrNull { text[it].isWhitespace() } ?: text.length
    val query = text.substring(start + 1, caret)
    return when {
        text[start] == '/' && start == 0 -> CompletionToken.Command(query, end)
        text[start] == '@' -> CompletionToken.File(query.replace('\\', '/'), start, end)
        else -> null
    }
}

/** The text with [token] replaced by [choice] and the caret after it, on a space to go on typing. */
fun completed(text: String, token: CompletionToken, choice: String): Pair<String, Int> {
    val rest = text.substring(token.end)
    val gap = if (rest.firstOrNull()?.isWhitespace() == true) "" else " "
    return text.substring(0, token.start) + choice + gap + rest to token.start + choice.length + 1
}

/** What to insert at [caret] of [text] so that [piece] stands there apart from its neighbours, and the caret after it, on a space to go on typing. */
fun apart(text: String, caret: Int, piece: String): Pair<String, Int> {
    val before = if (caret > 0 && !text[caret - 1].isWhitespace()) " " else ""
    val spaced = text.getOrNull(caret) == ' '
    val inserted = before + piece + if (spaced) "" else " "
    return inserted to caret + inserted.length + if (spaced) 1 else 0
}

/** The commands [query] may stand for: those it begins, then those with a word it begins (`review` of `code-review`), then those holding it. */
fun matchingCommands(commands: List<SlashCommand>, query: String): List<SlashCommand> = ranked(commands, query) { command, wanted ->
    val name = command.name.lowercase()
    when {
        name.startsWith(wanted) -> 0
        name.split('-', ':', '_').any { it.startsWith(wanted) } -> 1
        wanted in name -> 2
        else -> null
    }
}

/** The command a message calls when it is one of [commands]; other text beginning with `/`, such as a path, is none. */
fun calledCommand(text: String, commands: Collection<String>): String? =
    text.takeIf { it.startsWith("/") }?.drop(1)?.takeWhile { !it.isWhitespace() }?.takeIf { it in commands }

const val MAX_FILES = 50

/** The [paths] [query] may stand for, those whose name matches before those matching elsewhere, short before long; at most [MAX_FILES]. */
fun matchingFiles(paths: List<String>, query: String): List<String> {
    if (query.isEmpty()) return paths.sortedBy { path -> path.count { it == '/' } }.take(MAX_FILES)
    return ranked(paths.filter { it.contains(query, ignoreCase = true) }.sortedBy { it.length }, query) { path, wanted ->
        val name = path.trimEnd('/').substringAfterLast('/').lowercase()
        when {
            name.startsWith(wanted) -> 0
            wanted in name -> 1
            else -> 2
        }
    }.take(MAX_FILES)
}

private fun <T> ranked(items: List<T>, query: String, rank: (T, String) -> Int?): List<T> {
    val wanted = query.lowercase()
    return items.mapNotNull { item -> rank(item, wanted)?.let { it to item } }.sortedBy { it.first }.map { it.second }
}

/** What choosing [path] puts in the message. */
fun fileChoice(path: String) = mention(path)

/** The files and the directories they are in, those with a `/` at the end. */
fun withDirectories(files: List<String>): List<String> {
    val directories = LinkedHashSet<String>()
    for (file in files) {
        var end = file.lastIndexOf('/')
        while (end > 0 && directories.add(file.substring(0, end + 1))) end = file.lastIndexOf('/', end - 1)
    }
    return directories.toList() + files
}
