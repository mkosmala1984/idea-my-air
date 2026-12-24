package dev.myair.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.openapi.application.EDT
import dev.myair.actions.GitFailure
import dev.myair.folders.ChangeSource
import dev.myair.folders.Plan
import dev.myair.planview.PlanFiles
import dev.myair.planview.briefCoordinatorAtStart
import dev.myair.planview.newFolderPlace
import dev.myair.projects.ProjectChanges
import dev.myair.projects.ProjectsService
import dev.myair.projects.ThreadRequest
import dev.myair.projects.threadViews
import dev.myair.service.ClaudeSessionsService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.isDirectory
import java.time.Instant
import java.time.ZoneId

/** Lets the coordinator of a Claude project, a plan whose manager runs its tasks as threads, and the threads themselves work with it. */
@Suppress("FunctionName")
class ProjectsMcpToolset : McpToolset {
    override fun isExperimental() = false

    @McpTool
    @McpDescription(
        "Reads a Claude project, a plan whose manager (the coordinator) runs its tasks as threads: settings, paused, how many threads are working, " +
            "threads (task, state, session, branch, cwd, the head of the last report; state is one of needs_input, failed, ready (its branch has changes to review), starting, working, idle, resolved), " +
            "suggested (pending tasks without a thread; waitsFor names dependencies not done), and memory (the notes' names and descriptions; the notes are files in memoryDir).",
    )
    suspend fun my_air_project_get(
        @McpDescription("The plan's folder path, as my_air_plan_get gives it.") plan: String,
    ): String = expected {
        val folderId = resolve(plan)
        val (path, content, project) = withContext(Dispatchers.EDT) {
            val folders = ClaudeSessionsService.getInstance().folders
            Triple(folders.pathOf(folderId), checkNotNull(folders.find(folderId)?.plan), service().project(folderId))
        }
        val live = withContext(Dispatchers.EDT) { ClaudeSessionsService.getInstance().live }
        withContext(Dispatchers.IO) {
            val threads = threadViews(project, content, live, Instant.now(), service()::changed)
            val coordinator = PlanFiles.getInstance().store.read().byFolder[folderId]?.session
            projectJson(path, content, project, threads, coordinator, service().notes(folderId), service().memoryDir(folderId), ZoneId.systemDefault())
        }
    }

    @McpTool
    @McpDescription(
        "Makes a Claude project: a plan whose manager (the coordinator) hands its tasks to threads, background sessions working at the same time. " +
            "Call it only when the user asked for a project in this conversation. plan names an existing plan folder, which keeps its tasks and manager, or a new folder, made here under an existing one. " +
            "Then add milestones and tasks with my_air_plan_apply. The coordinator is the plan's manager: to make a session it, this one too, call my_air_plan_set_manager afterwards; " +
            "without a manager a new session becomes it once the user opens the plan. A session that runs already gets thread reports only after the user chooses Restart Coordinator on the plan tab's Threads card: tell them. " +
            "Returns plan, created (the folder was made), coordinator (null without one) and role (what the coordinator has to know, when the plan has a manager: follow it if that is you).",
    )
    suspend fun my_air_project_create(
        @McpDescription("The folder path of the plan, such as shop/fixes: an existing plan, or a new folder whose parent exists.") plan: String,
        @McpDescription("For a new folder: what is true once the project is finished, Markdown; the plan's ideal state.") goal: String? = null,
        @McpDescription("For a new folder: the absolute directory its sessions work in; default: its parent folder's.") dir: String? = null,
        @McpDescription("JSON object of settings, any of start (auto|propose), maxThreads, base, model, effort, permissionMode, addDirs, disabledMcpServers, as my_air_project_apply takes them; name only what the user asked for.") settings: String? = null,
    ): String = expected {
        val project = ProjectChanges.newProject(settings ?: "{}")
        val workdir = dir?.let(Path::of)
        if (workdir != null) require(workdir.isAbsolute && withContext(Dispatchers.IO) { workdir.isDirectory() }) { "no such absolute directory: $dir" }
        withContext(Dispatchers.EDT) {
            val sessions = ClaudeSessionsService.getInstance()
            sessions.foldersError?.let { throw McpExpectedError("Cannot read ${sessions.structureFile}: $it") }
            val existing = sessions.folders.findByPath(plan)
            val folderId = if (existing != null) {
                require(existing.plan != null) { "the folder '$plan' holds no plan: make it one with my_air_folders_apply (add_plan)" }
                require(existing.id !in ProjectsService.getInstance().projects) { "the plan '$plan' is a Claude project already; change it with my_air_project_apply" }
                require(goal == null && workdir == null) { "goal and dir are for a new folder; '$plan' exists" }
                existing.id
            } else {
                val (parent, name) = newFolderPlace(sessions.folders, plan)
                UUID.randomUUID().toString().also { id ->
                    sessions.updateFolders(ChangeSource.MCP) {
                        val made = it.createFolder(parent, id, name, plan = Plan(description = goal?.trim()?.ifEmpty { null }))
                        if (workdir == null) made else made.setWorkdir(id, workdir.toString())
                    }
                }
            }
            ProjectsService.getInstance().create(folderId, project)
            briefCoordinatorAtStart(folderId)
            val coordinator = PlanFiles.getInstance().store.read().byFolder[folderId]?.session
            projectCreatedJson(sessions.folders.pathOf(folderId), existing == null, coordinator, ProjectsService.getInstance().coordinatorPrompt(folderId).takeIf { coordinator != null })
        }
    }

    @McpTool
    @McpDescription(
        "Changes a Claude project. Everything named is checked first, so a wrong change leaves the project as it was. changes is a JSON array applied in order: " +
            "{\"op\":\"remember\",\"name\":\"retry-limits\",\"description\":\"one line, at most 150 characters\",\"body\":\"Markdown\"} (keeps a note every later thread sees in its index; the name is lowercase words joined by -, and an existing note of that name is replaced), " +
            "{\"op\":\"forget\",\"name\":\"retry-limits\"}, {\"op\":\"stop_thread\",\"task\":\"T8\"} (it keeps its session and branch and can be woken), " +
            "and only when the user asked for it: {\"op\":\"set_settings\",\"start\":\"auto|propose\",\"maxThreads\":3,\"base\":\"main\",\"model\":\"opus\",\"effort\":\"high\",\"permissionMode\":\"auto\",\"addDirs\":[],\"disabledMcpServers\":[]} " +
            "(any of them; null clears base, model and effort; they count for threads started later), {\"op\":\"pause\"} (stops every thread, starts none and holds reports back), {\"op\":\"resume\"}. Returns ok.",
    )
    suspend fun my_air_project_apply(
        @McpDescription("The plan's folder path, as my_air_plan_get gives it.") plan: String,
        @McpDescription("The JSON array of changes.") changes: String,
    ): String = expected {
        val folderId = resolve(plan)
        service().apply(folderId, ProjectChanges.parse(changes))
        "ok"
    }

    @McpTool
    @McpDescription(
        "Starts the thread of a plan task of a Claude project: a Claude Code session in the background, in a git repository in a new worktree on a branch of its own. " +
            "A thread that ended is woken instead, under its session, with prompt as the next message; one that still runs is refused, write to it with SendMessage. " +
            "The thread gets the plan, its task and the memory index, but not this conversation, so prompt must say everything else it needs. " +
            "Its report reaches the coordinator by itself at the end of each turn; do not wait for it. " +
            "Refused while the project is paused or as many threads work as it allows. Returns task, name, job, cwd, branch and base.",
    )
    suspend fun my_air_thread_start(
        @McpDescription("The plan's folder path, as my_air_plan_get gives it.") plan: String,
        @McpDescription("The plan task's id, such as T12.") task: String,
        @McpDescription("The thread's first message, or the next one of a thread that ended.") prompt: String,
        @McpDescription("true: the user agreed to this start in this conversation. Needed in a project whose start is propose.") user_approved: Boolean? = null,
        @McpDescription("The project directory; default: the plan's working or bound directory.") dir: String? = null,
        @McpDescription("The branch the thread's branch is made off; default: the project's base, else the repository's default branch.") base: String? = null,
        @McpDescription("The name of the thread's branch; default: made from the task's id and title.") branch: String? = null,
        @McpDescription("claude --model; default: the project's.") model: String? = null,
        @McpDescription("claude --effort: low, medium, high, xhigh or max; default: the project's.") effort: String? = null,
    ): String = expected {
        val folderId = resolve(plan)
        threadStartedJson(service().start(folderId, task, ThreadRequest(prompt, dir?.let(Path::of), base, branch, model, effort, approved = user_approved == true)))
    }

    private suspend fun service(): ProjectsService = withContext(Dispatchers.EDT) { ProjectsService.getInstance() }

    /** The folder id of the project at folder path [plan]. */
    private suspend fun resolve(plan: String): String = withContext(Dispatchers.EDT) {
        val sessions = ClaudeSessionsService.getInstance()
        sessions.foldersError?.let { throw McpExpectedError("Cannot read ${sessions.structureFile}: $it") }
        val folder = requireNotNull(sessions.folders.findByPath(plan)?.takeIf { it.plan != null }) { "no plan folder at '$plan'" }
        val project = requireNotNull(ProjectsService.getInstance().projects[folder.id]) { "the plan '$plan' is not a Claude project" }
        project.onFailure { throw IllegalStateException("cannot read the project of '$plan': ${it.message}", it) }
        folder.id
    }

    /** Runs [block]; what the agent can act on, a refusal, a failed `git` or `claude`, reaches it with its message. */
    private suspend fun <T> expected(block: suspend () -> T): T = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        throw McpExpectedError(e.message ?: e.toString())
    } catch (e: IllegalStateException) {
        throw McpExpectedError(e.message ?: e.toString())
    } catch (e: GitFailure) {
        throw McpExpectedError(e.message ?: e.toString())
    }
}
