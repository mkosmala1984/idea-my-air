package dev.myair.mcp

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.openapi.application.EDT
import dev.myair.actions.Git
import dev.myair.actions.GitFailure
import dev.myair.claude.ClaudeSession
import dev.myair.claude.MY_AIR_NOTES_REF
import dev.myair.claude.attributeBlameCommits
import dev.myair.claude.blameCommits
import dev.myair.claude.parseTraceTranscript
import dev.myair.claude.readLocalSessionNote
import dev.myair.claude.writeLocalSessionNote
import dev.myair.folders.SessionFolders
import dev.myair.service.ClaudeSessionsService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

/**
 * Local trace archaeology tools over Claude Code transcripts and local-only Git Notes (`refs/notes/my-air-sessions`).
 * Never writes commit trailers and never pushes notes to remote repositories.
 */
@Suppress("FunctionName")
class TraceMcpToolset : McpToolset {
    override fun isExperimental() = false

    @McpTool
    @McpDescription(
        "Traces who/which local Claude Code sessions wrote lines of a file: runs git blame (optionally scoped to start_line..end_line) " +
            "and attributes each commit locally using (1) local-only git notes (refs/notes/my-air-sessions), (2) commit SHAs extracted " +
            "from local ~/.claude transcripts, and (3) fallback sessions that edited that file. Never reads or writes remote/Bitbucket trailers.",
    )
    suspend fun my_air_trace_blame(
        @McpDescription("Path to the file: absolute, or relative to dir.") path: String,
        @McpDescription("Optional 1-based inclusive start line.") start_line: Int? = null,
        @McpDescription("Optional 1-based inclusive end line (defaults to start_line when start_line is set).") end_line: Int? = null,
        @McpDescription("Optional working directory when path is relative.") dir: String? = null,
    ): String {
        val target = resolveFilePath(path, dir)
        val (sessions, folders) = snapshotSessions()
        return try {
            withContext(Dispatchers.IO) {
                val repoRoot = Git.root(target.parent) ?: throw McpExpectedError("'$target' is not inside a git repository")
                val rel = repoRoot.relativize(target).toString().replace('\\', '/')
                val commits = blameCommits(repoRoot, rel, start_line, end_line)
                val attributed = attributeBlameCommits(
                    commits = commits,
                    sessions = sessions,
                    targetFile = target,
                    readNote = { sha -> readLocalSessionNote(repoRoot, sha) },
                )
                traceBlameJson(rel, start_line, end_line, attributed) { sid ->
                    folders.folderOf(sid)?.let(folders::pathOf)
                }
            }
        } catch (e: McpExpectedError) {
            throw e
        } catch (e: GitFailure) {
            throw McpExpectedError(e.message ?: e.toString())
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: e.toString())
        }
    }

    @McpTool
    @McpDescription(
        "Reads a normalized, noise-filtered local Claude Code session transcript with stable 0-based event indices for citing in " +
            "TraceQuote(session, event, quote) or Plan requirement evidence (trace <session>#<event> \"<quote>\"). " +
            "Pass event to inspect one exact event and its turn context, or from_turn/to_turn/query/include_tools to browse turns.",
    )
    suspend fun my_air_trace_read(
        @McpDescription("The session id (full or unique prefix).") session: String,
        @McpDescription("Optional 1-based start turn.") from_turn: Int? = null,
        @McpDescription("Optional 1-based end turn.") to_turn: Int? = null,
        @McpDescription("Optional space-separated keywords (case-insensitive) to filter matching turns.") query: String? = null,
        @McpDescription("Whether to include tool calls and thinking blocks inside turns; default false.") include_tools: Boolean = false,
        @McpDescription("Optional 0-based event index to read one exact event in full.") event: Int? = null,
    ): String {
        val (sessions, _) = snapshotSessions()
        val found = findSessionByIdOrPrefix(sessions, session)
        val transcript = found.transcript ?: throw McpExpectedError("session '${found.id}' has no local transcript file")
        return try {
            withContext(Dispatchers.IO) {
                val events = parseTraceTranscript(transcript)
                if (event != null) traceEventJson(found.id, found.title, events, event)
                else traceTurnsJson(found.id, found.title, events, from_turn, to_turn, query, include_tools)
            }
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: e.toString())
        }
    }

    @McpTool
    @McpDescription(
        "Links a local git commit to a Claude session ID in local-only git notes (refs/notes/my-air-sessions). " +
            "Does not change commit messages or SHAs and is never pushed by default git push.",
    )
    suspend fun my_air_trace_link(
        @McpDescription("Path to any directory inside the git repository.") dir: String,
        @McpDescription("Commit ref or SHA (e.g. HEAD or a 7-40 char SHA).") commit: String,
        @McpDescription("The Claude session ID to record locally on that commit.") session: String,
    ): String {
        val path = try {
            Path.of(dir).toAbsolutePath().normalize()
        } catch (e: InvalidPathException) {
            throw McpExpectedError("invalid dir '$dir': ${e.message}")
        }
        if (!path.exists() || !path.isDirectory()) throw McpExpectedError("directory '$dir' does not exist")
        return try {
            withContext(Dispatchers.IO) {
                val repoRoot = Git.root(path) ?: throw McpExpectedError("'$path' is not inside a git repository")
                val resolvedSha = Git.resolveCommit(repoRoot, commit)
                writeLocalSessionNote(repoRoot, resolvedSha, session.trim())
                GsonBuilder().disableHtmlEscaping().create().toJson(
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("commit", resolvedSha)
                        addProperty("session", session.trim())
                        addProperty("notesRef", MY_AIR_NOTES_REF)
                    },
                )
            }
        } catch (e: GitFailure) {
            throw McpExpectedError(e.message ?: e.toString())
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: e.toString())
        }
    }

    private suspend fun snapshotSessions(): Pair<List<ClaudeSession>, SessionFolders> = withContext(Dispatchers.EDT) {
        val service = ClaudeSessionsService.getInstance()
        service.listed.toList() to service.folders
    }

    private fun resolveFilePath(path: String, dir: String?): Path {
        val given = try {
            Path.of(path)
        } catch (e: InvalidPathException) {
            throw McpExpectedError("invalid path '$path': ${e.message}")
        }
        val resolved = if (given.isAbsolute) {
            given.normalize()
        } else {
            val base = dir?.takeIf { it.isNotBlank() }?.let {
                try { Path.of(it).toAbsolutePath().normalize() } catch (e: InvalidPathException) { throw McpExpectedError("invalid dir '$dir'") }
            } ?: throw McpExpectedError("relative path '$path' requires dir")
            base.resolve(given).normalize()
        }
        if (!resolved.exists() || resolved.isDirectory()) throw McpExpectedError("file '$resolved' does not exist")
        return resolved
    }

    private fun findSessionByIdOrPrefix(sessions: List<ClaudeSession>, query: String): ClaudeSession {
        val exact = sessions.firstOrNull { it.id == query }
        if (exact != null) return exact
        val matches = sessions.filter { it.id.startsWith(query) }
        return when (matches.size) {
            1 -> matches.single()
            0 -> throw McpExpectedError("no session '$query'")
            else -> throw McpExpectedError("session prefix '$query' matches ${matches.size} sessions: ${matches.take(5).joinToString { it.id }}")
        }
    }
}
