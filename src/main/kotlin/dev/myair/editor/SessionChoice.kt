package dev.myair.editor

import dev.myair.actions.Git
import dev.myair.prompt.mention
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

/** Lines of a file, counted from 1, both included. */
data class LineSpan(val first: Int, val last: Int) {
    init {
        require(first in 1..last) { "no lines $first to $last" }
    }
}

/**
 * The lines the characters from [start] until [end] of [text] touch, null when nothing is selected. A selection that ends at
 * the start of a line does not count that line.
 */
fun selectedLines(text: CharSequence, start: Int, end: Int): LineSpan? {
    if (start == end) return null
    fun lineAt(offset: Int) = 1 + (0 until offset).count { text[it] == '\n' }
    return LineSpan(lineAt(start), lineAt(end - 1))
}

/**
 * How claude reads [file] named in a message: `@path`, with `#L10` or `#L10-L25` for [lines], quoted when the path has a
 * space. The path is relative to [dir], the directory claude's process runs in, when the file lies in it, else absolute.
 */
fun fileReference(file: Path, lines: LineSpan?, dir: Path?): String {
    val path = if (dir != null && file.startsWith(dir)) dir.relativize(file) else file
    val span = when {
        lines == null -> ""
        lines.first == lines.last -> "#L${lines.first}"
        else -> "#L${lines.first}-L${lines.last}"
    }
    return mention(path.invariantSeparatorsPathString + span)
}

/** Where a file lies or a session works: its work tree, and the main checkout of the repository that belongs to. */
data class TreePlace(val tree: Path, val repository: Path)

/** The [TreePlace] of [dir], null outside a repository. Reads git's files, so not for the EDT. */
fun treePlace(dir: Path): TreePlace? = Git.head(dir)?.root?.let { TreePlace(it, Git.mainCheckout(it)) }

/** How near a session is to a file, nearest first. */
enum class Nearness { SAME_FOLDER, SAME_REPOSITORY, OTHER_PROJECT }

/** The session shown in [tab], which works in [dir]; [used] is 0 for the one the user looked at last, null for one not looked at since the IDE started. */
data class SessionPlace<T>(val tab: T, val dir: Path, val place: TreePlace, val used: Int?)

/** [file] lies in [place]; for one in no repository that is the place of the window's project, and it is also near a session whose directory holds it. */
data class FilePlace(val file: Path, val place: TreePlace, val inRepository: Boolean)

fun nearness(file: FilePlace, session: SessionPlace<*>): Nearness = when {
    session.place.tree == file.place.tree || !file.inRepository && file.file.startsWith(session.dir) -> Nearness.SAME_FOLDER
    session.place.repository == file.place.repository -> Nearness.SAME_REPOSITORY
    else -> Nearness.OTHER_PROJECT
}

sealed interface SessionChoice<T> {
    data class Take<T>(val session: SessionPlace<T>) : SessionChoice<T>

    /** The user chooses among [sessions], the nearest first, or starts a new one. */
    data class Ask<T>(val sessions: List<SessionPlace<T>>) : SessionChoice<T>
}

/**
 * The open session that something about [file] goes to: of those working in the file's work tree the one the user looked at
 * last, or the only one. Otherwise the user is asked: none works there, or none of several was looked at yet. A session of
 * another work tree or another project is never taken without asking.
 */
fun <T> chooseSession(file: FilePlace, sessions: List<SessionPlace<T>>): SessionChoice<T> {
    val here = sessions.filter { nearness(file, it) == Nearness.SAME_FOLDER }
    val taken = here.filter { it.used != null }.minByOrNull { it.used!! } ?: here.singleOrNull()
    if (taken != null) return SessionChoice.Take(taken)
    return SessionChoice.Ask(sessions.sortedWith(compareBy({ nearness(file, it) }, { it.used ?: Int.MAX_VALUE })))
}
