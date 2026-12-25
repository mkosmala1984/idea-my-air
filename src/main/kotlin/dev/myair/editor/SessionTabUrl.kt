package dev.myair.editor

import dev.myair.sessionview.SessionStart
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.ForkOrigin
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/** What a session tab's path in [ClaudeSessionFileSystem] names: enough to start the tab again after a restart. */
data class SessionTabRef(val sessionId: String, val cwd: Path, val project: Path, val profile: String, val look: SessionLook = SessionLook.TERMINAL)

/**
 * `<sessionId>?cwd=<cwd>&project=<project>`, then `&profile=<profile>` unless it is `default` and `&look=view` for a tab
 * that shows no terminal, the values URL-encoded, so the path holds no `/` of its own; a path without a profile, as tabs
 * saved before profiles, reads as `default`.
 */
fun sessionTabPath(sessionId: String, cwd: Path, project: Path, profile: String, look: SessionLook = SessionLook.TERMINAL) =
    "$sessionId?cwd=${encode(cwd.toString())}&project=${encode(project.toString())}" +
        (if (profile == DEFAULT_PROFILE) "" else "&profile=${encode(profile)}") +
        if (look == SessionLook.TERMINAL) "" else "&look=$VIEW_LOOK"

private const val VIEW_LOOK = "view"
private val TAB_PATH_KEYS = setOf("cwd", "project")
private val OPTIONAL_TAB_PATH_KEYS = setOf("profile", "look")

fun parseSessionTabPath(path: String): SessionTabRef {
    val sessionId = path.substringBefore('?')
    require(sessionId.isNotEmpty() && '?' in path) { "not a session tab path: $path" }
    val pairs = path.substringAfter('?').split('&').map { it.substringBefore('=') to it.substringAfter('=', "") }
    val values = pairs.toMap()
    require(pairs.size == values.size && values.keys - OPTIONAL_TAB_PATH_KEYS == TAB_PATH_KEYS && values["look"].let { it == null || it == VIEW_LOOK }) { "not a session tab path: $path" }
    return SessionTabRef(
        sessionId, Path.of(decode(values.getValue("cwd"))), Path.of(decode(values.getValue("project"))),
        values["profile"]?.let(::decode) ?: DEFAULT_PROFILE, if ("look" in values) SessionLook.VIEW else SessionLook.TERMINAL,
    )
}

/**
 * `claude` resumes a session it has a transcript of; one closed before its first message has none and starts again under its
 * id, with the conversation it was to begin with when it is a [fork].
 */
fun restartArgs(sessionId: String, claudeHome: Path, fork: ForkOrigin? = null): List<String> = when {
    hasTranscript(sessionId, claudeHome) -> SessionStart.Resume(sessionId)
    fork != null -> SessionStart.Fork(sessionId, fork.source, fork.upTo, fork.title)
    else -> SessionStart.New(sessionId)
}.args

/** A project directory under [claudeHome] holds a transcript of [sessionId]. */
fun hasTranscript(sessionId: String, claudeHome: Path): Boolean = transcripts(sessionId, claudeHome).isNotEmpty()

/** Every copy of the transcript of [sessionId], in whichever project directories under [claudeHome]. */
internal fun transcripts(sessionId: String, claudeHome: Path): List<Path> {
    val projects = claudeHome.resolve("projects")
    return if (projects.isDirectory()) projects.listDirectoryEntries().map { it.resolve("$sessionId.jsonl") }.filter { it.exists() } else emptyList()
}

/**
 * The transcripts with the conversation the view shows for [sessionId]. One begun from another session, its [sourceOf], shows that
 * one's, and has no transcript before its first message.
 */
internal fun shownTranscripts(sessionId: String, claudeHome: Path, sourceOf: (String) -> String?): List<Path> =
    transcripts(sessionId, claudeHome).ifEmpty { sourceOf(sessionId)?.let { transcripts(it, claudeHome) }.orEmpty() }

private fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
private fun decode(value: String) = URLDecoder.decode(value, Charsets.UTF_8)
