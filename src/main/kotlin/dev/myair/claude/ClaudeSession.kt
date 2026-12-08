package dev.myair.claude

import dev.myair.store.DEFAULT_PROFILE
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * [lastMessage] is the time of the latest message of the conversation, not of the file: resuming a session appends lines
 * too. [changedFiles] are the files the agent wrote or edited, in the order it first touched them; [prompts] the first human prompts.
 * [project] is the main checkout when [cwd] is in one of its linked worktrees (`inProjects`), else the folder Claude
 * Desktop started the session in ([DesktopSessionReader]), else [cwd]. [desktop]: Claude Desktop runs the session.
 * [addedDirs] are the directories the session may use besides [cwd], as its latest environment snapshot lists them.
 * [model] and [effort]: what the latest reply of the model ran with; null before the first one.
 * [artifacts]: the artifacts the main conversation published, in the order first published.
 * [background]: the tasks the main conversation sent to the background, in the order launched; those without an
 * [BackgroundTask.end] also end with their process, which the transcript does not record.
 * [skills]: the skills `claude` listed to the main conversation, in its order. [mcpServers]: the MCP servers whose tools
 * it currently offers, sorted, without those waiting for a sign-in ([mcpServers] of the tool names).
 * [workDir]: where it works now, as its latest environment snapshot says; it follows `cd` into subfolders and
 * `EnterWorktree` into another work tree, while [cwd] stays where it started. [startBranch]: the branch checked out
 * when it started, null when none was. [continuedIn]: the session `/bg` continued this one in, under a new id.
 */
data class ClaudeSession(
    val id: String, val cwd: Path, val title: String, val lastMessage: Instant, val changedFiles: List<Path>, val prompts: List<String>,
    val brief: Brief? = null, val project: Path = cwd, val desktop: Boolean = false, val addedDirs: List<Path> = emptyList(),
    val model: String? = null, val effort: String? = null, val artifacts: List<Artifact> = emptyList(),
    val background: List<BackgroundTask> = emptyList(), val skills: List<String> = emptyList(), val mcpServers: List<String> = emptyList(),
    val workDir: Path = cwd, val startBranch: String? = null, val continuedIn: String? = null,
    val lastBranch: String? = null, val asks: Boolean = false,
    /** The `.jsonl` this session was read from (the copy that counts); null for a session not scanned. */
    val transcript: Path? = null,
    /** The name of the profile ([dev.myair.store.Profile]) whose directory holds the session. */
    val profile: String = DEFAULT_PROFILE,
    /** The canvas frames the main conversation added with `my_air_canvas_show`, in call order: how a frame learns its author. */
    val shownFrames: List<ShownFrame> = emptyList(),
    /** Main-conversation token usage and context-window state scanned from the transcript; null before any reply/compaction. */
    val usage: SessionUsage? = null,
    /** Number of active MCP tools per server (matching [mcpServers]); empty when none are offered. */
    val mcpToolCounts: Map<String, Int> = emptyMap(),
) {
    /**
     * Case-insensitive substring match on the title, the cwd, [startBranch] or [branch], the branch checked out where it
     * works now, or the [profile] unless it is `default`; every word of [query] must match one of them.
     */
    fun matches(query: String, branch: String?): Boolean {
        val fields = listOfNotNull(title, cwd.toString(), startBranch, branch, profile.takeIf { it != DEFAULT_PROFILE })
        return queryWords(query).all { word -> fields.any { it.contains(word, true) } }
    }

    /** Whether the last message came less than [days] days before [now]. */
    fun isWithin(days: Int, now: Instant): Boolean = lastMessage > now.minus(Duration.ofDays(days.toLong()))

    /** TreeState matches nodes by toString(), so a session keeps its selection while its title and time change. */
    override fun toString() = id
}

/** The words of a search [query]: what [ClaudeSession.matches] and the conversation index ([dev.myair.search.SessionIndex]) take it as. */
fun queryWords(query: String): List<String> = query.split(' ').filter { it.isNotEmpty() }

/** The tools a server waiting for a sign-in offers, and nothing else. */
private val AUTH_TOOLS = setOf("authenticate", "complete_authentication")

/** The servers of MCP [tools] (`mcp__<server>__<tool>`), sorted, but those offering only [AUTH_TOOLS]. */
fun mcpServers(tools: Collection<String>): List<String> = mcpToolCounts(tools).keys.toList()

/** Sorted map of MCP server name to tool count from [tools] (`mcp__<server>__<tool>`), excluding auth-only servers. */
fun mcpToolCounts(tools: Collection<String>): Map<String, Int> = tools
    .map { name -> name.split("__", limit = 3).also { check(it.size == 3 && it[0] == "mcp") { "not an MCP tool: $name" } } }
    .groupBy({ it[1] }, { it[2] })
    .filterValues { !AUTH_TOOLS.containsAll(it) }
    .entries.sortedBy { it.key }
    .associate { it.key to it.value.size }

/** Frame [frame] of the canvas folder [folder] (an id), as the result of a `my_air_canvas_show` call names it. */
data class ShownFrame(val folder: String, val frame: String)

/** An artifact as its latest publish named it; [path] is the local file published. */
data class Artifact(val id: String, val title: String, val url: String, val path: Path)

/**
 * A shell command, monitor, agent or workflow sent to the background; [id] is the one its notifications name. [output]:
 * the file `claude` writes its output to, as its launch or final notification names it. [end]: null while no final
 * notification has come. [model]: the model an agent runs on. [events]: how many event notifications a monitor sent,
 * the last at [lastEvent], with the latest events kept in [eventLog]. [usage]: what an agent or workflow used, as its
 * latest final notification counts it. [command]: what it runs, a shell's or monitor's command or an agent's prompt;
 * [script]: the file `claude` saved a workflow's script to.
 */
data class BackgroundTask(
    val id: String, val kind: Kind, val description: String, val started: Instant, val output: Path? = null, val end: End? = null,
    val model: String? = null, val events: Int = 0, val lastEvent: Instant? = null, val usage: Usage? = null,
    val command: String? = null, val script: Path? = null, val eventLog: List<MonitorEvent> = emptyList(),
) {
    enum class Kind { SHELL, MONITOR, AGENT, WORKFLOW }

    /** [summary] is `claude`'s own line about the end, which names a command's exit code; [result] is the `<result>` body when present. */
    data class End(val time: Instant, val status: Status, val summary: String, val result: String? = null)

    /** The statuses of a final notification, and [EXPIRED]: a monitor's timeout, which `claude` tells as an event. */
    enum class Status { COMPLETED, FAILED, KILLED, STOPPED, EXPIRED }

    /** [agents]: a workflow's agents, none for an agent. */
    data class Usage(val tokens: Long, val toolUses: Int, val agents: Agents?)

    data class Agents(val count: Int, val done: Int, val failed: Int)

    /** One event delivered by a [Kind.MONITOR] task. */
    data class MonitorEvent(val time: Instant, val text: String)
}

/** Whether this path is [dir] or a directory below it, comparing as text: see [dev.myair.folders.SessionFolders.projectFolder]. */
fun Path.isAtOrUnder(dir: String): Boolean {
    val path = toString()
    val separator = fileSystem.separator
    return path == dir || path.startsWith(dir.removeSuffix(separator) + separator)
}
