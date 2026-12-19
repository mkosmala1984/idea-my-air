package dev.myair.claude

import dev.myair.actions.Git
import java.nio.file.Path
import java.time.Instant

/** Local-only Git Notes namespace for linking commits to Claude sessions without touching commit messages or origin. */
const val MY_AIR_NOTES_REF = "refs/notes/my-air-sessions"

/** One commit found by `git blame --line-porcelain`, with the 1-based line numbers it owns in the queried range. */
data class BlameCommit(
    val sha: String,
    val author: String,
    val timestamp: Instant?,
    val summary: String,
    val lines: List<Int>,
)

/** How a session was matched to a blamed commit. */
enum class AttributionKind(val wire: String) {
    GIT_NOTE("git-note"),
    TRANSCRIPT_COMMIT("transcript-commit"),
    CHANGED_FILE("changed-file"),
}

/** One Claude session attributed to a blamed commit. */
data class AttributedSession(
    val id: String,
    val title: String,
    val match: AttributionKind,
    val lastMessage: Instant,
)

/** One blamed commit paired with its attributed Claude sessions. */
data class BlameAttribution(
    val commit: BlameCommit,
    val sessions: List<AttributedSession>,
)

/** Reads local-only session IDs stored on [commit] under [MY_AIR_NOTES_REF]; empty when none exist. */
fun readLocalSessionNote(root: Path, commit: String): List<String> = runCatching {
    Git.run(root, "--no-optional-locks", "notes", "--ref=$MY_AIR_NOTES_REF", "show", commit, ok = setOf(0, 1))
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()
}.getOrDefault(emptyList())

/**
 * Records [sessionId] in local-only [MY_AIR_NOTES_REF] on [commit] and configures `notes.rewriteRef` so local
 * `amend`/`rebase` carry the note forward. Never pushed to `origin` by default `git push`.
 */
fun writeLocalSessionNote(root: Path, commit: String, sessionId: String) {
    require(sessionId.isNotBlank() && sessionId.none { it == '\n' || it == '\r' }) { "invalid session id '$sessionId'" }
    val existing = readLocalSessionNote(root, commit)
    if (sessionId in existing) return
    val body = (existing + sessionId).joinToString("\n")
    Git.run(root, "notes", "--ref=$MY_AIR_NOTES_REF", "add", "-f", "-m", body, commit)
    val rewrite = Git.run(root, "config", "--get-all", "notes.rewriteRef", ok = setOf(0, 1)).lines().map(String::trim)
    if (MY_AIR_NOTES_REF !in rewrite) {
        Git.run(root, "config", "--add", "notes.rewriteRef", MY_AIR_NOTES_REF)
    }
}

/** Runs `git blame --line-porcelain` on [relativePath] (optionally scoped to 1-based [startLine]..[endLine]) and parses commits. */
fun blameCommits(root: Path, relativePath: String, startLine: Int? = null, endLine: Int? = null): List<BlameCommit> {
    val args = mutableListOf("--no-optional-locks", "blame", "--line-porcelain")
    if (startLine != null) {
        val end = endLine ?: startLine
        require(startLine >= 1 && end >= startLine) { "invalid line range $startLine..$end" }
        args += "-L"
        args += "$startLine,$end"
    }
    args += "--"
    args += relativePath
    val out = Git.run(root, *args.toTypedArray())
    return parsePorcelainBlame(out)
}

/** Pure parser for `git blame --line-porcelain` output, grouping lines per commit in first-seen order. */
fun parsePorcelainBlame(porcelain: String): List<BlameCommit> {
    val header = Regex("""^([0-9a-f]{40}) \d+ (\d+)(?: \d+)?$""")
    class Acc(val sha: String, var author: String = "", var time: Instant? = null, var summary: String = "", val lines: MutableList<Int> = ArrayList())
    val bySha = LinkedHashMap<String, Acc>()
    var current: Acc? = null
    for (line in porcelain.lineSequence()) {
        val m = header.matchEntire(line)
        if (m != null) {
            val sha = m.groupValues[1]
            val lineNum = m.groupValues[2].toInt()
            current = bySha.getOrPut(sha) { Acc(sha) }
            current.lines += lineNum
            continue
        }
        val acc = current ?: continue
        when {
            line.startsWith("author ") -> if (acc.author.isEmpty()) acc.author = line.removePrefix("author ").trim()
            line.startsWith("author-time ") -> if (acc.time == null) {
                line.removePrefix("author-time ").trim().toLongOrNull()?.let { acc.time = Instant.ofEpochSecond(it) }
            }
            line.startsWith("summary ") -> if (acc.summary.isEmpty()) acc.summary = line.removePrefix("summary ").trim()
        }
    }
    return bySha.values
        .filter { !it.sha.all { c -> c == '0' } } // skip uncommitted boundary pseudo-sha
        .map { BlameCommit(it.sha, it.author, it.time, it.summary, it.lines) }
}

/**
 * Attributes each blamed [BlameCommit] to local Claude sessions using (in priority order):
 * 1. Local git notes (`refs/notes/my-air-sessions`)
 * 2. Commit SHAs extracted directly from local JSONL transcripts (`extractCommitsFromTranscript`)
 * 3. Sessions whose `changedFiles` include [targetFile] (when neither 1 nor 2 matched)
 */
fun attributeBlameCommits(
    commits: List<BlameCommit>,
    sessions: List<ClaudeSession>,
    targetFile: Path,
    readNote: (sha: String) -> List<String> = { emptyList() },
    commitsOf: (ClaudeSession) -> Set<String> = { s -> s.transcript?.let(::extractCommitsFromTranscript).orEmpty() },
): List<BlameAttribution> {
    val byId = sessions.associateBy { it.id }
    val normalizedTarget = targetFile.toAbsolutePath().normalize()
    val fileTouchers = sessions
        .filter { s -> s.changedFiles.any { it.toAbsolutePath().normalize() == normalizedTarget } }
        .sortedByDescending { it.lastMessage }
    // Lazily scan transcripts only for sessions in the same repo/file neighborhood or all sessions when needed.
    val commitIndex by lazy {
        val map = HashMap<String, MutableList<ClaudeSession>>()
        for (s in sessions) {
            for (sha in commitsOf(s)) {
                map.getOrPut(sha.lowercase()) { ArrayList() }.add(s)
            }
        }
        map
    }

    return commits.map { commit ->
        val matched = LinkedHashMap<String, AttributedSession>()
        // 1. Local git notes
        for (sid in readNote(commit.sha)) {
            val s = byId[sid]
            matched[sid] = AttributedSession(sid, s?.title ?: sid, AttributionKind.GIT_NOTE, s?.lastMessage ?: Instant.EPOCH)
        }
        // 2. Transcript commit SHA match (exact or 7+ prefix)
        val shaLower = commit.sha.lowercase()
        for ((recordedSha, list) in commitIndex) {
            if (shaLower == recordedSha || (recordedSha.length >= 7 && shaLower.startsWith(recordedSha))) {
                for (s in list) {
                    matched.putIfAbsent(s.id, AttributedSession(s.id, s.title, AttributionKind.TRANSCRIPT_COMMIT, s.lastMessage))
                }
            }
        }
        // 3. Fallback: sessions that edited this file (at most 5 newest)
        if (matched.isEmpty()) {
            for (s in fileTouchers.take(5)) {
                matched.putIfAbsent(s.id, AttributedSession(s.id, s.title, AttributionKind.CHANGED_FILE, s.lastMessage))
            }
        }
        BlameAttribution(commit, matched.values.toList())
    }
}
