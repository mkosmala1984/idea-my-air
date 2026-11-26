package dev.myair.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import com.intellij.openapi.application.EDT
import dev.myair.actions.Git
import dev.myair.actions.GitFailure
import dev.myair.actions.createWorktree
import dev.myair.actions.rememberBase
import dev.myair.actions.runningDirs
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.editor.SessionTerminals
import dev.myair.editor.planPrompt
import dev.myair.editor.PlanStart
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.folders.Folder
import dev.myair.folders.FolderChanges
import dev.myair.folders.PlanChanges
import dev.myair.folders.SessionFolders
import dev.myair.review.ReviewService
import dev.myair.review.managedReviewFolder
import dev.myair.canvas.CanvasService
import dev.myair.canvas.managedCanvasFolder
import dev.myair.canvas.canvasHandoverMessage
import dev.myair.canvasview.CanvasTabs
import dev.myair.planview.sessionTabAndProcess
import dev.myair.planview.takeOver
import dev.myair.store.Canvas
import dev.myair.tabs.SessionTab
import dev.myair.service.ClaudeSessionsService
import dev.myair.planview.PlanEditor
import dev.myair.planview.PlanFiles
import dev.myair.planview.PlanOpener
import dev.myair.planview.managerRefusal
import dev.myair.store.ProfileStore
import dev.myair.store.Profile
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.PlanManager
import dev.myair.MyAirSettings
import com.intellij.openapi.fileEditor.FileEditorManager
import dev.myair.store.Preset
import dev.myair.store.PresetStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.UUID
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Lets an agent file sessions into the user's folders and keep the plans of plan folders. The tools do not ask the user
 * anything themselves: their descriptions tell the agent to get approval in the conversation first where it is needed,
 * and every write leaves a snapshot to undo it.
 */
@Suppress("FunctionName")
class FoldersMcpToolset : McpToolset {
    // The default is experimental, which may hide the tools.
    override fun isExperimental() = false

    @McpTool
    @McpDescription(
        "Finds Claude Code sessions of the user, newest first, one page at a time. All filters are optional and combine. " +
        "Each session has id, title, project (the directory claude ran in), lastMessage (when its latest message was written), folder (its path in the user's " +
        "folders: the plan folder of the task its brief names, else where the user filed it, else null when the user kept it in sessions, else the folder its brief names, else the folder its project is bound to; null when unfiled), its first human prompts (cut short), the number of files it changed and, when query was found in a message of the conversation, match: the text around it. The result " +
        "has total, the number of all matches: fetch the next page with offset until it is covered.",
    )
    suspend fun my_air_sessions_find(
        @McpDescription("Earliest last message, inclusive: <n>d or <n>h before now (7d, 12h), a date (2026-10-17) or a local date-time (2026-10-24T09:00).")
        since: String? = null,
        @McpDescription("Latest last message, inclusive, in the same forms; a date covers the whole day.")
        until: String? = null,
        @McpDescription("Words that must each occur, ignoring case, in the title, the project path, the branch the session started on or the branch checked out where it works now; or all together in one message of the conversation (what the user and the agent said, not tool calls or their results), where a word may be any fragment of at least 3 characters and accents are ignored, but not ł.")
        query: String? = null,
        @McpDescription("Folder path such as shop/fixes: sessions filed in it or any folder below it.")
        folder: String? = null,
        @McpDescription("true: only unfiled sessions; false: only filed ones. Cannot be true together with folder.")
        unfiled: Boolean? = null,
        @McpDescription("Matches to skip, default 0.")
        offset: Int? = null,
        @McpDescription("Page size, default $DEFAULT_LIMIT, at most $MAX_LIMIT.")
        limit: Int? = null,
    ): String {
        // Off the EDT: the index is a database file.
        val content = query?.takeIf { it.isNotBlank() }
            ?.let { withContext(Dispatchers.IO) { ClaudeSessionsService.getInstance().searchContent(it) } }.orEmpty()
        return withFolders { service, folders ->
            val now = ZonedDateTime.now()
            findSessions(service.sessions, folders, now, since, until, query, folder, unfiled, offset, limit, content, service::branchOf).toJson(folders, now.zone)
        }
    }

    @McpTool
    @McpDescription(
        "Starts a new Claude Code session in a My Air tab of this IDE: claude runs there with prompt as its first message, " +
            "after the prompt of the configuration named in preset when it has one (such as /code-review, prompt then adding a PR number). " +
            "Start one only when the user asked for it in this conversation. The new session does not see this conversation, " +
            "so its prompt must say everything it needs. Arguments left out take the values of the configuration named in " +
            "preset, else claude's own settings, in the IDE project's directory. Returns the new session's id, cwd (where it " +
            "runs: the new worktree when one was made) and project.",
    )
    suspend fun my_air_session_start(
        @McpDescription("The session's first message; may be left out when the configuration has a prompt, which goes before it.") prompt: String? = null,
        @McpDescription("The project directory it starts in; default: the IDE project's.") dir: String? = null,
        @McpDescription("claude --model: opus, sonnet, haiku or a full model id.") model: String? = null,
        @McpDescription("claude --effort: low, medium, high, xhigh or max.") effort: String? = null,
        @McpDescription("JSON array of directories for claude --add-dir.") add_dirs: String? = null,
        @McpDescription("true: start in a new worktree of dir's repository, off base.") worktree: Boolean? = null,
        @McpDescription(
            "Required with worktree: the branch the worktree checks out (for a remote one such as origin/main, its local " +
                "namesake); when another worktree holds it and cannot be freed, a new branch off it.",
        )
        base: String? = null,
        @McpDescription("Only with worktree: a new branch of this name off base, checked out in the worktree.") branch: String? = null,
        @McpDescription("A plan task id such as T12: the session is filed in that task's plan folder and gets the plan as context.") plan_task: String? = null,
        @McpDescription("The name of a session configuration of the user; the other arguments replace its fields.") preset: String? = null,
        @McpDescription(
            "A folder path such as shop/fixes: the session is filed there and, without dir, runs in the working directory or " +
                "bound directory of that folder or the nearest folder above it having either. A canvas folder whose canvas has no " +
                "manager yet (one my_air_folders_apply just made) gets the session as its manager instead: it runs in the canvas's " +
                "tab beside the canvas, its system prompt holds the canvas rules and the OpenUI reference, prompt is its first " +
                "message, and without dir or such a directory it runs in the IDE project's directory; plan_task is refused then. " +
                "In a canvas folder that has a manager, the session is only filed there.",
        )
        folder: String? = null,
        @McpDescription("Profile name, a Claude Code config directory listed in My Air's settings; default: default.") profile: String? = null,
    ): String {
        val project = currentCoroutineContext().project
        val (start, plan, folderId, running, sessionProfile, canvas) = onEdt { service ->
            val saved = if (preset == null) emptyList()
            else PresetStore.INSTANCE.read().getOrElse { throw IllegalArgumentException("Cannot read ${PresetStore.INSTANCE.file}: ${it.message}") }
            val filed = folder?.let { requireNotNull(service.folders.findByPath(it)) { "no folder '$it'" } }
            // A canvas folder with no manager yet: the session becomes it, starting where New Canvas starts one.
            val canvas = filed?.id?.takeIf { id ->
                CanvasService.getInstance().canvases[id]?.let { read ->
                    requireNotNull(read.getOrNull()) { "cannot read the canvas of '$folder': ${read.exceptionOrNull()?.message}" }.manager == null
                } == true
            }
            require(canvas == null || plan_task == null) { "'$folder' is a canvas folder without a manager, whose manager the session becomes; a manager takes no plan_task" }
            val folderDir = filed?.let { service.folders.startFolder(it.id)?.startDir }
            require(filed == null || canvas != null || folderDir != null) { "no folder at or above '$folder' has a working or bound directory" }
            val start = sessionStartPreset(saved, preset, dir ?: folderDir, model, effort, add_dirs, worktree, base, profile)
            require(branch == null || start.worktree) { "branch without worktree" }
            val plan = plan_task?.let { service.folders.requireTask(it) }?.let { (folder, task) -> PlanStart(folder.id, task.id) }
            Started(start, plan, filed?.id ?: plan?.folderId, runningDirs(), ProfileStore.getInstance().byName(start.profile ?: DEFAULT_PROFILE), canvas)
        }
        val sessionProject = start.dir(projectBase(project))
        val args = expected {
            val missing = start.missingDirs(sessionProject)
            require(missing.isEmpty()) { "not directories: ${missing.joinToString()}" }
            start.claudeArgs(firstMessage(start, prompt))
        }
        val id = UUID.randomUUID().toString()
        val repo = if (start.worktree) withContext(Dispatchers.IO) { expected { Git.repo(sessionProject) } } else null
        val cwd = if (repo == null) sessionProject else withContext(Dispatchers.IO) { expected { createWorktree(repo, checkNotNull(start.base), branch, id, running) } }
        withContext(Dispatchers.EDT) {
            repo?.let { rememberBase(it, checkNotNull(start.base)) }
            if (canvas == null) ClaudeSessionOpener.startNew(project, sessionProject, cwd, id, args, plan, folderId, sessionProfile)
            else expected {
                // Checked again: the worktree may have taken a while.
                require(CanvasService.getInstance().canvas(canvas).manager == null) { "the canvas of '$folder' got a manager meanwhile" }
                CanvasTabs.getInstance().adopt(project, canvas, PlanManager(id, cwd, sessionProject, sessionProfile.name), null, args)
            }
        }
        return startedJson(id, cwd, sessionProject)
    }

    @McpTool
    @McpDescription(
        "The user's folder tree in their order:each folder's path, kind (review on a review folder, read it with " +
            "my_air_review_get; canvas on a canvas folder, whose tab shows the frames my_air_canvas_show adds, read " +
            "my_air_canvas_language before showing one; absent on other folders), the directories bound to it (empty for most), plan (for a " +
            "plan folder how many of its tasks are done, else null; read it with my_air_plan_get), workdir (where new sessions " +
            "started from it or a subfolder run, unless a nearer folder has one or a bound directory; it holds no sessions; " +
            "else null), the ids of sessions the user filed " +
            "directly in it (sessions whose brief names it show there too but are not listed), and its subfolders. A bound folder also holds every session run in a bound directory or a directory " +
            "below it (worktrees included) not filed in another folder; the most specific binding wins.",
    )
    suspend fun my_air_folders_get(): String = withFolders { _, folders -> treeJson(folders) }

    @McpTool
    @McpDescription(
        "Applies changes to the user's folders, all or none, in one write that leaves a snapshot for undo. " +
        "Only apply what the user approved: first show them a table (session title | project | current folder | " +
        "proposed folder, new folders marked) and wait for their ok. Ask about every delete separately, saying how many " +
        "sessions filed there go to their brief's folder, their project's folder or the unfiled list. Folders are addressed by path, names joined by /, matched ignoring case. " +
        "changes is a JSON array applied in order, each change seeing the result of the previous ones: " +
        "{\"op\":\"create\",\"path\":\"shop/fixes\"} (the parent must exist), " +
        "{\"op\":\"create\",\"path\":\"shop/my-air\",\"dirs\":[\"E:\\\\dev\\\\my-air\"],\"plan\":true} (dirs optional: directories as " +
        "my_air_sessions_find spells a project; the folder holds their sessions filed in no other folder, new ones too; a directory " +
        "binds to one folder; deleting the folder unbinds them. plan optional: a plan folder, holding milestones and tasks, see " +
        "my_air_plan_get; no plan folder lies in another, so a project with several plans has them as plan folders inside " +
        "its bound folder), " +
        "{\"op\":\"add_plan\",\"path\":\"shop/my-air\"} (makes an existing folder a plan folder), " +
        "{\"op\":\"create\",\"path\":\"shop/Canvas: flaky tests\",\"canvas\":true} (canvas optional: a canvas folder, whose tab " +
        "shows the frames my_air_canvas_show adds beside its manager's terminal; the folder's name does not make it one. It may lie in a " +
        "plan folder, never in a review or canvas folder, and holds no plan, review or canvas folder), " +
        "{\"op\":\"add_canvas\",\"path\":\"shop/fixes\"} (makes an existing folder a canvas folder, under the same rules). " +
        "A new canvas has no manager and no tab open: start its manager with my_air_session_start (folder: its path), which opens " +
        "the tab, or make a running session its manager with my_air_canvas_set_manager; the user opening it from the tree starts one too. " +
        "The snapshot does not cover canvas.json: my_air_history_restore removes a created canvas folder, but cannot make a folder " +
        "turned into a canvas plain again. " +
        "{\"op\":\"bind\",\"path\":\"shop/my-air\",\"dir\":\"E:\\\\dev\\\\my-air-web\"}, {\"op\":\"unbind\",\"dir\":\"E:\\\\dev\\\\my-air-web\"}, " +
        "{\"op\":\"set_workdir\",\"path\":\"shop/fixes\",\"dir\":\"E:\\\\dev\\\\shop\"} (an existing directory new sessions started from " +
        "the folder or below run in, holding no sessions; any number of folders may share one; dir null clears it), " +
        "{\"op\":\"rename\",\"path\":\"shop/fixes\",\"name\":\"bugs\"}, " +
        "{\"op\":\"move\",\"path\":\"shop/fixes\",\"to\":\"store\",\"index\":0} (to null is the top level; index optional, default last), " +
        "{\"op\":\"delete\",\"path\":\"shop/fixes\"} (its sessions go to their brief's or project's folder, else become unfiled; a plan in it is deleted too), " +
        "{\"op\":\"assign\",\"session\":\"<id>\",\"path\":\"shop/fixes\"} (path null takes it out of its folder; a session of a bound project then shows in that project's folder). " +
        "Returns the folder tree after the change.",
    )
    suspend fun my_air_folders_apply(@McpDescription("The JSON array of changes.") changes: String): String = withFolders { service, _ ->
        val scanned = service.sessions.map { it.id }.toSet()
        val projects = service.sessions.map { it.cwd.toString() }.toSet()
        val canvases = CanvasService.getInstance()
        lateinit var applied: FolderChanges.Applied
        service.updateFolders(ChangeSource.MCP) {
            FolderChanges.apply(it, changes, scanned, projects, ReviewService.getInstance().onDiskIds, canvases.onDiskIds).also { a -> applied = a }.folders
        }
        // After the structure, unlike New Canvas: a refused change list then leaves no canvas.json that add_canvas made for an existing folder.
        applied.canvases.forEach { canvases.create(it, Canvas(null, 1, emptyList())) }
        treeJson(service.folders)
    }

    @McpTool
    @McpDescription(
        "The plans of the project a directory belongs to, as a JSON array: the plan folder that the folder bound to the " +
            "directory (or to one above it) is or lies in, else every plan folder below that bound folder; then every plan folder whose workdir is " +
            "the directory or one above it. Each plan has folder " +
            "(its path, the plan's name, which my_air_plan_apply takes), its directories, manager (the id of the session the plan's tab shows beside it, null before the tab first opened), description (the plan's ideal state, Markdown, as for " +
            "milestones and tasks), constraints (Markdown the work in the plan follows, or null), decisions (id D<n>, date, text, session: " +
            "the id of the session that took it or null; in the order added), requirements (id R<n>, text, eval: assert, code, questions or judge, " +
            "tasks: ids of the plan's tasks delivering it, evidence: the items proving it, status derived from the evidence: unproven when it " +
            "is empty, not_done when any item starts with 'not done: ', else proven), review (status not_done, in_progress or done, commit, date, " +
            "blockers with id B<n>, text and resolved; null before a review), and milestones (id, title, description, status open or done) with their tasks (id, title, description, status: pending, in_progress, waiting for the user, blocked by someone else, done or " +
            "canceled; next: the next step), each task with the sessions whose brief names it. Fails when the directory has no plan.",
    )
    suspend fun my_air_plan_get(@McpDescription("A directory of the project, normally the session's working directory.") dir: String): String =
        withFolders { service, folders -> folders.plansJson(planFolders(folders, dir), service.sessions, service.live, PlanFiles.getInstance().store.read(), ZoneId.systemDefault()) }

    @McpTool
    @McpDescription(
        "Changes one plan my_air_plan_get returned, all or none, in one write that leaves a snapshot for undo. " +
            "Add tasks and keep their status and next step current freely; delete or move milestones and tasks only after the " +
            "user agreed. changes is a JSON array applied in order: " +
            "{\"op\":\"set_description\",\"description\":\"...\"} (sets the plan's ideal state, Markdown; null clears it), " +
            "{\"op\":\"add_milestone\",\"title\":\"...\",\"description\":\"...\",\"index\":0} (description and index optional, index default last), " +
            "{\"op\":\"add_task\",\"milestone\":\"M1\",\"title\":\"...\",\"description\":\"...\",\"index\":0}, " +
            "{\"op\":\"update\",\"id\":\"T4\",\"title\":\"...\",\"description\":\"...\",\"status\":\"waiting\",\"next\":\"...\"} (fields " +
            "optional; description or next null clears it; a milestone takes title, description and status open or done). " +
            "Descriptions are Markdown: what the plan, milestone or task is about and how it is to be done, not its progress. " +
            "{\"op\":\"move\",\"id\":\"T4\",\"milestone\":\"M2\",\"index\":0} (index after the move; milestone optional for a task, its own " +
            "by default, and not given for a milestone), " +
            "{\"op\":\"delete\",\"id\":\"T4\"} (a milestone only when all its tasks are done or canceled). " +
            "Plan sections: {\"op\":\"set_constraints\",\"constraints\":\"...\"} (Markdown rules the work follows; null clears), " +
            "{\"op\":\"add_decision\",\"text\":\"...\",\"session\":\"<session id>\"} (D<n>, dated today; session optional), " +
            "{\"op\":\"add_requirement\",\"text\":\"...\",\"eval\":\"code\",\"tasks\":[\"T2\"],\"index\":0} (R<n>, text one sentence on one line; eval says how it is proven: " +
            "assert, code, questions or judge; tasks and index optional, tasks of this plan, each once), " +
            "{\"op\":\"add_evidence\",\"id\":\"R1\",\"evidence\":\"commit 4c91271\"} (one item, exactly one of: 'test <Class> › <name>', " +
            "'commit <7-40 lowercase hex>', 'checked: <what was done>', 'not done: <why>'; a requirement with evidence and no 'not done:' item is proven, " +
            "with one it is not done), " +
            "{\"op\":\"set_review\",\"status\":\"in_progress\",\"commit\":\"abc1234\"} (status not_done, in_progress or done, dated today; " +
            "commit optional: kept when absent, null clears it, else 7-40 lowercase hex), " +
            "{\"op\":\"add_blocker\",\"text\":\"...\"} (B<n>, a finding of the review, one line). " +
            "update and delete take R<n>, D<n> and B<n> ids too: update R1 takes text, eval, tasks and evidence (an array replacing the list), " +
            "D1 takes text, B1 takes text and resolved (true or false). " +
            "New ids (M<n>, T<n>) are unique across all plans and never reused; R<n>, D<n> and B<n> within the plan. Returns the plan after the change.",
    )
    suspend fun my_air_plan_apply(
        @McpDescription("The plan's folder path, as my_air_plan_get gives it.") plan: String,
        @McpDescription("The JSON array of changes.") changes: String,
    ): String = withFolders { service, folders ->
        val id = requireNotNull(folders.findByPath(plan)?.takeIf { it.plan != null }) { "no plan folder at '$plan'" }.id
        service.updateFolders(ChangeSource.MCP) { PlanChanges.apply(it, id, changes, LocalDate.now()) }
        service.folders.planJson(checkNotNull(service.folders.find(id)), service.sessions, service.live, PlanFiles.getInstance().store.read(), ZoneId.systemDefault())
    }

    @McpTool
    @McpDescription(
        "Makes another session the manager of a plan: the session the plan's tab shows beside the plan, told that it manages it. " +
            "Call it only when the user asked for it in this conversation. To move a manager to another directory, start a " +
            "session there with my_air_session_start (folder: the plan's path) and pass its id here. The session must not " +
            "manage a plan already, nor run outside this IDE or as a background job. It is filed in the plan folder and shows in " +
            "the plan's tab, opened here, its own tab closing while its process runs on there; the previous manager's process " +
            "runs on without a tab until it is idle, so the previous manager may call this itself. my_air_history_restore does " +
            "not undo it: call this again with the previous manager. Returns the plan's path, dirs and workdir, manager (the new " +
            "one's id, cwd and project), previous (the previous manager's id, null when the plan had none) and hint (what to " +
            "fix when the manager runs outside the plan's directories, else null).",
    )
    suspend fun my_air_plan_set_manager(
        @McpDescription("The plan's folder path, as my_air_plan_get gives it.") plan: String,
        @McpDescription("The id of the session to manage the plan.") session: String,
    ): String {
        val project = currentCoroutineContext().project
        return withFolders { service, folders ->
            val folder = requireNotNull(folders.findByPath(plan)?.takeIf { it.plan != null }) { "no plan folder at '$plan'" }
            val files = PlanFiles.getInstance()
            val (tab, running, manager) = handover(service, folders, folder.id, session)
            service.updateFolders(ChangeSource.MCP) { it.assign(session, folder.id) }
            val filed = service.folders
            val message = planPrompt(filed, checkNotNull(filed.find(folder.id)), null, MyAirSettings.getInstance().briefs, manager = true)
            val previous = files.adopt(folder.id, manager, running, listOf("--", message))
            PlanOpener.editors(folder.id).forEach(PlanEditor::showManager)
            val editor = PlanOpener.openHere(project, folder.id)
            editor.takeOver(tab, running, message)
            managerSetJson(filed.pathOf(folder.id), checkNotNull(filed.find(folder.id)), manager, previous)
        }
    }

    @McpTool
    @McpDescription(
        "Makes a session the manager of a canvas folder: the session the canvas's tab shows beside the canvas, the one clicks on " +
            "the canvas are sent to. Use it to give an existing session, such as this one, a canvas: create the folder with " +
            "my_air_folders_apply (create with canvas true), then pass the session's id here. Call it only when the user asked for " +
            "it in this conversation. The session must manage no plan, review or canvas already, nor run outside this IDE or as a " +
            "background job. It is filed in the canvas folder and shows in the canvas's tab, opened here, its own tab closing while " +
            "its process runs on there; it is sent the canvas manager's brief (the canvas rules, without the OpenUI reference, which " +
            "my_air_canvas_language gives), and gets the whole manager prompt in its system prompt from its next start. A previous manager's process runs on without a tab until it is idle. " +
            "my_air_history_restore does not undo it. Returns canvas (the folder's path), manager (id, cwd, project) and previous " +
            "(the previous manager's id, null when the canvas had none).",
    )
    suspend fun my_air_canvas_set_manager(
        @McpDescription("The canvas folder's path, as my_air_folders_get gives it.") folder: String,
        @McpDescription("The id of the session to manage the canvas.") session: String,
    ): String {
        val project = currentCoroutineContext().project
        return withFolders { service, folders ->
            val target = requireNotNull(folders.findByPath(folder)?.takeIf { it.id in CanvasService.getInstance().canvases }) { "no canvas folder at '$folder'" }
            val (tab, running, manager) = handover(service, folders, target.id, session)
            val message = canvasHandoverMessage(target.id, target.name, CanvasService.getInstance().canvas(target.id))
            val (editor, previous) = CanvasTabs.getInstance().adopt(project, target.id, manager, running, listOf("--", message))
            editor.takeOver(tab, running, message)
            canvasManagerSetJson(folders.pathOf(target.id), manager, previous)
        }
    }

    /** Session [session] as the new manager of folder [folderId], refused as [managerRefusal] says: its tab and process here ([sessionTabAndProcess]), and the manager. */
    private fun handover(service: ClaudeSessionsService, folders: SessionFolders, folderId: String, session: String): Handover {
        val terminals = SessionTerminals.getInstance()
        val (tab, running) = sessionTabAndProcess(session)
        val scanned = service.sessions.firstOrNull { it.id == session }
        val refusal = managerRefusal(
            PlanFiles.getInstance().store.read(), folderId, session, scanned != null || running != null, service.live[session],
            running != null, running != null && terminals.starting(running), managedReviewFolder(ReviewService.getInstance().reviews, session)?.let(folders::pathOf),
            managedCanvasFolder(CanvasService.getInstance().canvases, session)?.let(folders::pathOf), folders::pathOf,
        )
        require(refusal == null) { refusal!! }
        return Handover(tab, running, PlanManager(session, running?.cwd ?: scanned!!.cwd, running?.project ?: scanned!!.project, running?.profile?.name ?: scanned!!.profile))
    }

    @McpTool
    @McpDescription(
        "Snapshots of the folder structure, newest first, each taken just before a change: name, taken, source " +
        "(ui: the user in the tree; auto: a new session filed, or one continued by /clear; mcp: a change list; brief: a folder a session's brief created; restore: a " +
        "restore), and its folder and session counts.",
    )
    suspend fun my_air_history_list(): String = onEdt { it.history.toJson() }

    @McpTool
    @McpDescription(
        "Replaces the folder structure, plans included, with a snapshot from my_air_history_list; the replaced version is snapshotted too. " +
        "To undo the user's last change made by an agent, restore the newest snapshot with source mcp. Restoring replaces " +
        "everything, so any snapshot newer than the one restored marks a change that will be lost: name those to the user " +
        "and ask before restoring. Returns the folder tree after the restore.",
    )
    suspend fun my_air_history_restore(@McpDescription("The snapshot's name.") name: String): String = withFolders { service, _ ->
        val restored = try {
            SessionFolders.parse(service.history.read(name))
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("snapshot '$name' is not a valid structure: ${e.message}", e)
        }
        service.updateFolders(ChangeSource.RESTORE) { it.restore(restored) }
        treeJson(service.folders)
    }

    /** The folder tree of [folders] with its review and canvas folders marked; on the EDT, where both services keep their state. */
    private fun treeJson(folders: SessionFolders) =
        folders.treeJson(ReviewService.getInstance().reviews.keys, CanvasService.getInstance().canvases.keys)

    /** The plan folders of [dir], or an error telling the agent how one is made. */
    private fun planFolders(folders: SessionFolders, dir: String): List<Folder> = folders.planFoldersOf(Path.of(dir)).ifEmpty {
        val bound = folders.projectFolder(Path.of(dir))
        throw IllegalArgumentException(
            "'$dir' has no plan" + (bound?.let { " (it is bound to folder '${folders.pathOf(it.id)}')" } ?: "") +
                ". With the user's approval, my_air_folders_apply creates a plan folder" + (bound?.let { " inside '${folders.pathOf(it.id)}'" } ?: " bound to the directory") +
                " (create with plan true), makes a folder a plan folder (add_plan) or sets a plan folder's workdir to it (set_workdir).",
        )
    }

    /** Runs [block] on the EDT, where the service's state lives; an input error reaches the agent with its message. */
    private suspend fun <T> onEdt(block: (ClaudeSessionsService) -> T): T = withContext(Dispatchers.EDT) { expected { block(ClaudeSessionsService.getInstance()) } }

    /** Runs [block]; an input error, or a failed `git` (whose message carries its stderr), reaches the agent with its message. */
    private fun <T> expected(block: () -> T): T = try {
        block()
    } catch (e: IllegalArgumentException) {
        throw McpExpectedError(e.message ?: e.toString())
    } catch (e: GitFailure) {
        throw McpExpectedError(e.message!!)
    }

    /** Like [onEdt], for tools that need the folders; an unreadable `structure.json` is reported, as Folders mode shows it. */
    private suspend fun <T> withFolders(block: (ClaudeSessionsService, SessionFolders) -> T): T = onEdt { service ->
        service.foldersError?.let { throw McpExpectedError("Cannot read ${service.structureFile}: $it") }
        block(service, service.folders)
    }
}

private data class Started(val start: Preset, val plan: PlanStart?, val folderId: String?, val running: List<Path>, val profile: Profile, val canvas: String?)

private data class Handover(val tab: SessionTab?, val running: ClaudeSessionVirtualFile?, val manager: PlanManager)
