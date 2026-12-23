package dev.myair.toolwindow

import dev.myair.actions.Commit
import dev.myair.actions.Git
import dev.myair.actions.GitState
import dev.myair.claude.Artifact
import dev.myair.claude.BackgroundLiveTelemetry
import dev.myair.claude.BackgroundTask
import dev.myair.claude.Brief
import dev.myair.claude.ClaudeSession
import dev.myair.claude.ContextMeter
import dev.myair.claude.SessionUsage
import dev.myair.claude.SkillOrigin
import dev.myair.claude.contextMeter
import dev.myair.claude.subagentTokens
import dev.myair.folders.Milestone
import dev.myair.folders.PlanTask
import dev.myair.folders.SessionFolders
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.io.path.exists
import kotlin.io.path.extension

/** The file types of the session's own writing, as Claude Desktop's Outputs lists them: plans, notes, pages. */
val OUTPUT_EXTENSIONS = setOf("md", "html")

/**
 * What the context pane shows of a session. [project] is the name of its project folder, [worktree] whether it runs in
 * a linked worktree of it; [files] the files it wrote outside [git]'s work tree (all of them while git is unknown),
 * first touch first, since the work tree's show among the changes; [outputs] the [OUTPUT_EXTENSIONS] ones of all it wrote,
 * the newest first; [background] its tasks, the unended ones first in the order launched, then the ended ones, the
 * latest end first; [live] whether it has a process; [git] null outside a work tree and while it is being read.
 * [cwd] is the folder it works in: where it started, unless it moved to another work tree, whose root it is then.
 * [startedIn] is where it started when that is another work tree; [startBranch] the branch it started on when that is
 * not the one checked out now. [commits]: [git]'s branch since its merge base ([Git.commits]). [gitError]: why git could not read [cwd].
 */
data class SessionContext(
    val title: String, val age: String, val model: String?, val effort: String?, val profile: String,
    val project: String, val projectPath: Path, val cwd: Path, val worktree: Boolean, val startedIn: Path?, val startBranch: String?,
    val desktop: Boolean,
    val addedDirs: List<AddedDirBranch>, val brief: Brief?, val files: List<Path>, val outputs: List<Path>, val artifacts: List<Artifact>,
    val background: List<BackgroundTask>, val live: Boolean, val cwdExists: Boolean, val git: GitState?, val commits: List<Commit>, val gitError: String?,
    val mcpServers: List<String>, val skills: List<String>,
    val meter: ContextMeter? = null, val usage: SessionUsage? = null, val subagentTokens: Long = 0L, val mcpToolCounts: Map<String, Int> = emptyMap(),
)

/** A directory added to a session, with the [branch] checked out in it (null outside a repository) or why git could not tell ([error]). */
data class AddedDirBranch(val path: Path, val branch: String?, val error: String?)

/**
 * What git said of a session, read together: the [state] of the folder it works in, which is [workTree] ([workTreeOf]),
 * the [commits] of its branch since the merge base (none without one), and the branch of each directory added to it.
 */
data class GitRead(val state: Result<GitState?>, val commits: List<Commit>, val workTree: Path, val addedBranches: Map<Path, Result<String?>>)

/** [git]: null while not read. [ClaudeSession.changedFiles] keeps the order files were first written, without repeats. */
fun contextOf(session: ClaudeSession, cwdExists: Boolean, live: Boolean, read: GitRead?, now: Instant = Instant.now()): SessionContext {
    val git = read?.state?.getOrNull()
    val workTree = read?.workTree ?: session.cwd
    return SessionContext(
        session.title, shortAge(session.lastMessage, now), session.model, session.effort, session.profile,
        (session.project.fileName ?: session.project).toString(), session.project, workTree, workTree != session.project,
        session.cwd.takeIf { it != workTree }, session.startBranch?.takeIf { git != null && it != git.branch },
        session.desktop,
        session.addedDirs.map { dir ->
            val branch = read?.addedBranches?.get(dir)
            AddedDirBranch(dir, branch?.getOrNull(), branch?.exceptionOrNull()?.let { it.message.orEmpty() })
        },
        session.brief, session.changedFiles.filterNot { git != null && it.startsWith(git.root) },
        session.changedFiles.filter { it.extension.lowercase() in OUTPUT_EXTENSIONS }.reversed(), session.artifacts,
        session.background.sortedWith(BACKGROUND_ORDER),
        live, cwdExists, git, read?.commits.orEmpty(), read?.state?.exceptionOrNull()?.let { it.message.orEmpty() }, session.mcpServers, session.skills,
        contextMeter(session), session.usage, subagentTokens(session), session.mcpToolCounts,
    )
}

/** Reads what git says of [session]'s folders, off the EDT; an added directory that is gone has no branch. */
fun gitRead(session: ClaudeSession): GitRead {
    val main = runCatching {
        val state = Git.state(session.workDir)
        val commits = state?.let { git -> git.mergeBase?.let { Git.commits(git.root, it, git.branch.takeUnless { git.detached }) } }.orEmpty()
        val workTree = state?.let { workTreeOf(session.cwd, session.workDir, it.root) } ?: session.cwd
        Triple(state, commits, workTree)
    }
    return GitRead(
        main.map { it.first }, main.getOrNull()?.second.orEmpty(), main.getOrNull()?.third ?: session.cwd,
        session.addedDirs.associateWith { runCatching { if (it.exists()) Git.branchOf(it) else null } },
    )
}

/**
 * The folder a session that started in [cwd] works in now that it is in [workDir], [root] being the root of the work
 * tree [workDir] is in: [root] when the session moved to another work tree, as `EnterWorktree` moves it, else [cwd]; a
 * `cd` within the tree it started in moves nothing.
 */
fun workTreeOf(cwd: Path, workDir: Path, root: Path): Path = if (workDir != cwd && (!cwd.exists() || Git.root(cwd) != root)) root else cwd

/** The group of skills that come from no plugin: the user's, the project's and `claude`'s own. */
const val NO_PLUGIN = "No plugin"

/** [skills] grouped by the plugin a `plugin:skill` name comes from, in the listing's order: [NO_PLUGIN] first, then the plugins by name. */
fun skillGroups(skills: List<String>): List<Pair<String, List<String>>> = skills
    .groupBy { if (':' in it) it.substringBeforeLast(':') else NO_PLUGIN }
    .toList().sortedWith(compareBy({ it.first != NO_PLUGIN }, { it.first }))

/** The [pinned] ones of [skills] in the listing's order, shown above every group, and the [skillGroups] of the rest. */
fun skillSections(skills: List<String>, pinned: Set<String>): Pair<List<String>, List<Pair<String, List<String>>>> =
    skills.partition { it in pinned }.let { (pins, rest) -> pins to skillGroups(rest) }

/** Whether [origin] has an update, as its marketplace told at its last refresh; null when it does not tell. */
fun updateState(origin: SkillOrigin, zone: ZoneId): String? = when (origin.latest) {
    null -> null
    origin.installed -> "up to date" + origin.checked?.let { " as of ${DateTimeFormatter.ISO_LOCAL_DATE.format(it.atZone(zone))}" }.orEmpty()
    else -> "update available: ${origin.installed} → ${origin.latest}"
}

private val MODEL_ID = Regex("""claude-([a-z]+)((?:-\d{1,2})+)(?:-\d{8})?(\[1m])?""", RegexOption.IGNORE_CASE)

/** `claude-opus-5-5` as `Opus 5.5`, `claude-opus-4-6[1m]` as `Opus 4.6 · 1M`, a date suffix dropped; an id of another form as it is. */
fun modelName(id: String): String = MODEL_ID.matchEntire(id)?.let { m ->
    val base = m.groupValues[1].replaceFirstChar { it.uppercase() } + " " + m.groupValues[2].drop(1).replace('-', '.')
    if (m.groupValues[3].isNotEmpty()) "$base · 1M" else base
} ?: id

/** Concise one-line summary of the session's static context footprint (MCP servers/tools, skills, added dirs), or null when all empty. */
fun contextFootprint(mcpServers: List<String>, mcpToolCounts: Map<String, Int>, skills: List<String>, addedDirs: List<AddedDirBranch>): String? {
    val parts = buildList {
        if (mcpServers.isNotEmpty()) {
            val tools = mcpToolCounts.values.sum()
            val toolsPart = if (tools > 0) " ($tools tools)" else ""
            add("MCP: ${mcpServers.size} server${if (mcpServers.size == 1) "" else "s"}$toolsPart")
        }
        if (skills.isNotEmpty()) add("Skills: ${skills.size}")
        if (addedDirs.isNotEmpty()) add("Added dirs: ${addedDirs.size}")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** Filter choices for the Background card in Session Context. */
enum class BackgroundFilter(val label: String) {
    ALL("All"),
    RUNNING("Running"),
    AGENTS("Agents"),
    SHELL("Shell"),
    FAILED("Failed");

    fun shows(task: BackgroundTask, live: Boolean): Boolean = when (this) {
        ALL -> true
        RUNNING -> task.end == null && live
        AGENTS -> task.kind == BackgroundTask.Kind.AGENT
        SHELL -> task.kind != BackgroundTask.Kind.AGENT
        FAILED -> task.end?.status in FAILED_STATUSES
    }

    companion object {
        private val FAILED_STATUSES = setOf(BackgroundTask.Status.FAILED, BackgroundTask.Status.KILLED, BackgroundTask.Status.EXPIRED)
    }
}

/** Visual state of a background task for status icons across the tree and Session Context card. */
enum class BackgroundTaskVisualState { RUNNING, COMPLETED, FAILED, STOPPED }

/** Visual state of [task] given whether its parent session is [live]. */
fun backgroundVisualState(task: BackgroundTask, live: Boolean): BackgroundTaskVisualState {
    val end = task.end ?: return if (live) BackgroundTaskVisualState.RUNNING else BackgroundTaskVisualState.STOPPED
    return when (end.status) {
        BackgroundTask.Status.COMPLETED -> BackgroundTaskVisualState.COMPLETED
        BackgroundTask.Status.FAILED -> BackgroundTaskVisualState.FAILED
        BackgroundTask.Status.KILLED, BackgroundTask.Status.STOPPED, BackgroundTask.Status.EXPIRED -> BackgroundTaskVisualState.STOPPED
    }
}

/** Title of the Background card, showing running and total counts even while collapsed. */
fun backgroundCardTitle(tasks: List<BackgroundTask>, live: Boolean): String {
    val running = if (live) tasks.count { it.end == null } else 0
    return if (running > 0) "Background ($running running · ${tasks.size})" else "Background (${tasks.size})"
}

/**
 * Second-line preview for [task]: live activity while running, meaningful final `<result>` once ended, falling back
 * to the task's command or prompt (skipping harness handback/artifact-warning boilerplate).
 */
fun backgroundSubtitle(task: BackgroundTask, live: Boolean, telemetry: BackgroundLiveTelemetry?): String? {
    val running = task.end == null && live
    if (running) {
        telemetry?.activity?.takeIf(String::isNotBlank)?.let { return it }
    } else {
        meaningfulResultLine(task.end?.result)?.let { return it }
    }
    return task.command?.trim()?.replace(Regex("\\s+"), " ")?.takeIf(String::isNotEmpty)
        ?: task.end?.summary?.trim()?.takeIf(String::isNotEmpty)
}

private fun meaningfulResultLine(result: String?): String? = result
    ?.lineSequence()
    ?.map(String::trim)
    ?.firstOrNull { line ->
        line.isNotEmpty() &&
            !line.startsWith("<artifact-content-authored-by-others") &&
            !line.startsWith("&lt;artifact-content-authored-by-others") &&
            !line.startsWith("This agent read Artifact content") &&
            !line.startsWith("This agent's report was delivered to you as a message")
    }

/** Extra live counters for a running [task] from [telemetry], or null when ended or unavailable. */
fun backgroundLiveStats(task: BackgroundTask, live: Boolean, telemetry: BackgroundLiveTelemetry?, now: Instant = Instant.now()): String? {
    if (task.end != null || !live || telemetry == null) return null
    val parts = listOfNotNull(
        telemetry.toolUses?.let { "$it tools" },
        telemetry.tokens?.let { "${countText(it)} tokens" },
        telemetry.lastActivity?.let {
            val seconds = Duration.between(it, now).seconds.coerceAtLeast(0L)
            if (seconds < 5) "active just now" else "active ${durationText(Duration.ofSeconds(seconds))} ago"
        },
    )
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** Background tasks as the pane and the tree list them: the unended ones first, in the order launched, then the ended ones, latest first. */
val BACKGROUND_ORDER: Comparator<BackgroundTask> = compareBy(nullsFirst(reverseOrder())) { it.end?.time }

private val EXIT_CODE = Regex("exit code (\\d+)")
private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")

/**
 * What the pane says of [task] after its name: an agent's model; while it runs, the time it started in [zone]; once
 * ended, how, with the exit code of a failed command, and how long it took; a monitor's events; what an agent or
 * workflow used. A task without an end in a session without its process died with it, as the transcript does not record.
 */
fun backgroundState(task: BackgroundTask, live: Boolean, zone: ZoneId): String {
    fun clock(time: Instant) = CLOCK.format(time.atZone(zone))
    val end = task.end
    val state = when {
        end != null -> listOfNotNull(
            end.status.name.lowercase(),
            EXIT_CODE.find(end.summary)?.takeIf { end.status == BackgroundTask.Status.FAILED }?.let { "exit ${it.groupValues[1]}" },
            durationText(Duration.between(task.started, end.time)),
        )
        live -> listOf("since ${clock(task.started)}")
        else -> listOf("ended with its process")
    }
    val events = if (task.kind != BackgroundTask.Kind.MONITOR) null
    else task.lastEvent?.let { "${task.events} event${if (task.events == 1) "" else "s"}, last ${clock(it)}" } ?: "no events"
    val usage = task.usage?.let { u ->
        listOfNotNull(
            u.agents?.let { a -> "${a.done}/${a.count} agents" + if (a.failed > 0) ", ${a.failed} failed" else "" },
            "${countText(u.tokens)} tokens", "${u.toolUses} tools",
        )
    }.orEmpty()
    return (listOfNotNull(task.model?.removePrefix("claude-")) + state + listOfNotNull(events) + usage).joinToString(" · ")
}

/** `950`, `154k`, `1.4M`. */
fun countText(n: Long): String = when {
    n < 1000 -> "$n"
    n < 1_000_000 -> "${n / 1000}k"
    else -> String.format(Locale.ROOT, "%.1fM", n / 1_000_000.0)
}

/** Whole seconds under a minute, else the two largest units: `45 s`, `2 min 40 s`, `1 h 5 min`. */
fun durationText(duration: Duration): String {
    val s = duration.seconds
    return when {
        s < 60 -> "$s s"
        s < 3600 -> "${s / 60} min ${s % 60} s"
        else -> "${s / 3600} h ${s % 3600 / 60} min"
    }
}

/** Files inside the session's folder read relative to it; anything else keeps its full path. */
fun fileLabel(path: Path, cwd: Path) = if (path.startsWith(cwd)) cwd.relativize(path).toString() else path.toString()

/** The plan task a session's brief names: the plan folder's [path], its [milestone], the [task], and the [others] naming it, newest first. */
data class PlanContext(val folderId: String, val path: String, val milestone: Milestone, val task: PlanTask, val others: List<ClaudeSession>)

/** [session]'s [PlanContext], or null when its brief names no task that exists; [sessions] arrive newest first. */
fun planContextOf(session: ClaudeSession, structure: SessionFolders, sessions: List<ClaudeSession>): PlanContext? {
    val (folder, task) = structure.taskOf(session) ?: return null
    return PlanContext(
        folder.id, structure.pathOf(folder.id), folder.plan!!.milestones.first { task in it.tasks }, task,
        sessions.filter { it.id != session.id && it.brief?.planTask == task.id },
    )
}
