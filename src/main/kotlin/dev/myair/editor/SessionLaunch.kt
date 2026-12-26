package dev.myair.editor

import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.sessionview.SessionStart
import java.nio.file.Path

/** What a session's tab shows it as: claude's own terminal UI, or its thread drawn by My Air ([dev.myair.sessionpage.SessionView]). */
enum class SessionLook(val title: String) {
    TERMINAL("Terminal"), VIEW("Session View");

    val other: SessionLook get() = if (this == TERMINAL) VIEW else TERMINAL

    override fun toString() = title
}

/** A start of `claude` on a session: [flags] of its configuration, and [prompt], its first message, if any. */
data class SessionLaunch(val start: SessionStart, val flags: List<String>, val prompt: String?) {
    /** As claude's command line, where the message follows `--`. */
    val args: List<String> get() = start.args + flags + (if (prompt == null) emptyList() else listOf("--", prompt))
}

/** How far the process of a session's tab is ([SessionTerminals.startOf]). */
enum class StartState {
    STARTING, WAITS_FOR_TRUST, RUNS,

    /** No process of the tab: it shows a background job's session. */
    FOLLOWS_JOB,

    /** The process exited or did not start; the tab offers to start it again. */
    ENDED,
}

/** Reads [ClaudeSessionVirtualFile.claudeArgs]: the [SessionStart.args], flags, and maybe `--` with one message. */
fun sessionLaunch(claudeArgs: List<String>): SessionLaunch {
    require(claudeArgs.size >= 2) { "no session in $claudeArgs" }
    val start = when (claudeArgs[0]) {
        "--session-id" -> fork(claudeArgs) ?: SessionStart.New(claudeArgs[1])
        "--resume" -> SessionStart.Resume(claudeArgs[1])
        else -> throw IllegalArgumentException("neither a new session nor a resumed one: $claudeArgs")
    }
    val rest = claudeArgs.drop(start.args.size)
    val end = rest.indexOf("--")
    if (end < 0) return SessionLaunch(start, rest, null)
    require(rest.size == end + 2) { "not one message after --: $claudeArgs" }
    return SessionLaunch(start, rest.take(end), rest.last())
}

private fun fork(args: List<String>): SessionStart.Fork? {
    if (args.getOrNull(2) != "--resume") return null
    require(args.size >= 9) { "not a whole fork: $args" }
    return SessionStart.Fork(args[1], args[3], args[6], args[8]).also { require(it.args == args.take(9)) { "not a fork as My Air starts one: $args" } }
}

/**
 * How the tab first started by [first] starts again, its process gone, now that it shows [sessionId]: the conversation goes
 * on with the same flags. Its first message was read by claude, unless the session never got as far as a transcript.
 */
fun relaunch(first: SessionLaunch, sessionId: String, hasTranscript: Boolean): SessionLaunch = when {
    hasTranscript -> first.copy(start = SessionStart.Resume(sessionId), prompt = null)
    sessionId == first.start.sessionId -> first
    // Cleared, and nothing said since.
    else -> first.copy(start = SessionStart.New(sessionId), prompt = null)
}

/** [launch] in a terminal, which takes one message on its command line, with [messages] sent before it started. */
fun withMessages(launch: SessionLaunch, messages: List<String>): SessionLaunch =
    if (messages.isEmpty()) launch else launch.copy(prompt = (listOfNotNull(launch.prompt) + messages).joinToString("\n\n"))

/** The transcript a session goes on in: `--resume` from another folder copies it there, and the copy written last counts. */
fun transcriptOf(sessionId: String, claudeHome: Path): Path? = transcripts(sessionId, claudeHome).maxByOrNull { it.toFile().lastModified() }

/**
 * The status that counts for a session My Air hosts itself: the [registry]'s comes a moment late, so what the host knows,
 * that claude is [working] or [asks] the user, wins over it.
 */
fun hostedStatus(registry: SessionStatus?, working: Boolean, asks: Boolean): SessionStatus? = when {
    asks -> SessionStatus.NEEDS_INPUT
    working -> SessionStatus.WORKING
    else -> registry
}

/**
 * The process that already runs the session about to start, so that no second one writes to its transcript: null when none
 * does, when it is a background job's, which a tab attaches to, or when the user chose to start beside it ([allowed]).
 */
fun startBlocker(live: LiveSession?, allowed: Boolean): LiveSession? = live?.takeIf { it.job == null && !allowed }

/** What claude's terminal writes below its prompt, after a sign, for each permission mode. */
private val MODE_LINES = mapOf(
    "manual mode" to "manual", "accept edits" to "acceptEdits", "plan mode" to "plan", "auto mode" to "auto",
    "don't ask" to "dontAsk", "bypass permissions" to "bypassPermissions",
)
private val MODE_LINE = Regex("""^\s*[^\p{L}\p{N}\s❯>]{1,2} +(${MODE_LINES.keys.joinToString("|")}) on\b.*""")

/** The permission mode claude's terminal shows on its last [lines]; null when it shows none, as while it asks for a permission. */
fun terminalMode(lines: List<String>): String? =
    lines.takeLast(6).firstNotNullOfOrNull { MODE_LINE.matchEntire(it) }?.let { MODE_LINES.getValue(it.groupValues[1]) }
