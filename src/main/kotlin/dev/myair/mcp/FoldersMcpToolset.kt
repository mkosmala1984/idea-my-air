package dev.myair.mcp

import com.google.gson.JsonParser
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
import dev.myair.claude.TranscriptReplies
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.editor.SessionTerminals
import dev.myair.editor.ResumeRefused
import dev.myair.editor.planPrompt
import dev.myair.editor.resumeSession
import dev.myair.editor.PlanStart
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.folders.Folder
import dev.myair.folders.FolderChanges
import dev.myair.folders.PlanChanges
import dev.myair.folders.SessionFolders
import dev.myair.review.ReviewService
import dev.myair.review.managedReviewFolder
import dev.myair.bots.BotService
import dev.myair.bots.managedBotFolder
import dev.myair.canvas.CanvasService
import dev.myair.canvas.managedCanvasFolder
import dev.myair.canvas.canvasHandoverMessage
import dev.myair.canvasview.CanvasTabs
import dev.myair.planview.sessionTabAndProcess
import dev.myair.planview.takeOver
import dev.myair.store.Canvas
import dev.myair.tabs.SessionTab
import dev.myair.projects.ProjectsService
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
        "Each session has id, title, project (directory claude ran in), lastMessage, folder (path in user's folders; omitted when unfiled), " +
        "changedFiles count, liveStatus (when running) and match (snippet around query). Pass include_prompts true to also return truncated human prompts. " +
        "Result has total: fetch the next page with offset until covered.",
    )
    suspend fun my_air_sessions_find(
        @McpDescription("Earliest last message, inclusive: <n>d or <n>h before now (7d, 12h), a date (2026-10-17) or a local date-time (2026-10-24T09:00).")
        since: String? = null,
        @McpDescription("Latest last message, inclusive, in the same forms; a date covers the whole day.")
        until: String? = null,
        @McpDescription("Words that must each occur, ignoring case, in the title, project path, branch, or together in one conversation message (one of them of 3+ chars; accents and ł ignored).")
        query: String? = null,
        @McpDescription("Folder path such as shop/fixes: sessions filed in it or any folder below it.")
        folder: String? = null,
        @McpDescription("true: only unfiled sessions; false: only filed ones. Cannot be true together with folder.")
        unfiled: Boolean? = null,
        @McpDescription("Matches to skip, default 0.")
        offset: Int? = null,
        @McpDescription("Page size, default $DEFAULT_LIMIT, at most $MAX_LIMIT.")
        limit: Int? = null,
        @McpDescription("true: include truncated first human prompts; default false.")
        include_prompts: Boolean? = null,
    ): String {
        // Off the EDT: the index is a database file.
        val content = query?.takeIf { it.isNotBlank() }
            ?.let { withContext(Dispatchers.IO) { ClaudeSessionsService.getInstance().searchContent(it) } }.orEmpty()
        return withFolders { service, folders ->
            val now = ZonedDateTime.now()
            findSessions(service.sessions, folders, now, since, until, query, folder, unfiled, offset, limit, content, service::branchOf)
                .toJson(folders, now.zone, service.live, include_prompts == true)
        }
    }

    @McpTool
    @McpDescription(
        "Reads a session's live status, changed files and the last N assistant reply turns from its transcript, without reading the raw JSONL file.",
    )
    suspend fun my_air_session_tail(
        @McpDescription("Session id, as returned by my_air_sessions_find, my_air_session_start or my_air_plan_get.")
        session: String,
        @McpDescription("Number of newest reply turns to return (1..20, default 3).")
        limit: Int? = null,
    ): String {
        val count = limit ?: 3
        expected { require(count in 1..20) { "limit $count outside 1..20" } }
        val (found, live) = onEdt { service ->
            val s = requireNotNull(service.sessions.firstOrNull { it.id == session }) { "no session '$session'" }
            s to service.live[s.id]
        }
        val turns = found.transcript?.let { file -> withContext(Dispatchers.IO) { TranscriptReplies.read(file).turns } }.orEmpty()
        return sessionTailJson(found, live, turns, count, ZoneId.systemDefault())
    }

    @McpTool
    @McpDescription(
        "Starts a new Claude Code session in a My Air tab of this IDE: claude runs there with prompt as its first message, " +
            "after the prompt of the configuration named in preset when it has one (such as /code-review, prompt then adding a PR number). " +
            "Start one only when the user asked for it in this conversation. The new session does not see this conversation, " +
            "so its prompt must say everything it needs. Arguments left out take the values of the configuration named in " +
            "preset, else claude's own settings, in the IDE project's directory. Returns the new session's id, cwd (where it " +
            "runs: with worktree the one made, or the one that held the branch already) and project.",
    )
    suspend fun my_air_session_start(
        @McpDescription("The session's first message; may be left out when the configuration has a prompt, which goes before it.") prompt: String? = null,
        @McpDescription("The project directory it starts in; default: the IDE project's.") dir: String? = null,
        @McpDescription("claude --model: opus, sonnet, haiku or a full model id.") model: String? = null,
        @McpDescription("claude --effort: low, medium, high, xhigh or max.") effort: String? = null,
        @McpDescription("JSON array of directories for claude --add-dir.") add_dirs: String? = null,
        @McpDescription("true: start in a worktree of dir's repository on base, a new one unless a free one holds base already.") worktree: Boolean? = null,
        @McpDescription(
            "Required with worktree: the branch the worktree checks out (for a remote one such as origin/main, its local " +
                "namesake). A clean worktree that holds it already and that no session uses is taken as it is; when one with changes " +
                "or a session in it holds it, or the main checkout does, a new branch off it.",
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
            if (canvas == null) ClaudeSessionOpener.startNew(project, sessionProject, cwd, id, args, plan, folderId, sessionProfile, start.disabledMcpServers)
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
        "Resumes a finished Claude Code session in a My Air tab of this IDE: claude goes on with its conversation, in the session's " +
            "own directory and profile, with prompt as the next message. Resume one only when the user asked for it in this " +
            "conversation. Refused for an unknown session and for one that is running already (it has a liveStatus in " +
            "my_air_sessions_find), an idle one included: write to that one instead. Returns the session's id, cwd and project once " +
            "claude was given the prompt; waitsFor, when present, says what the user must answer in the tab before claude reads it.",
    )
    suspend fun my_air_session_resume(
        @McpDescription("Session id, as returned by my_air_sessions_find.") session: String,
        @McpDescription("The session's next message. It sees its own conversation, but not this one.") prompt: String,
    ): String {
        val resumed = try {
            resumeSession(currentCoroutineContext().project, session, prompt)
        } catch (e: ResumeRefused) {
            throw McpExpectedError(e.message!!)
        }
        return resumedJson(session, resumed)
    }

    @McpTool
    @McpDescription(
        "The user's folder tree in their order: path, kind (review, canvas or bot when applicable), dirs, workdir, plan progress, " +
            "sessionCount (or sessions ids when include_sessions is true), and subfolders.",
    )
    suspend fun my_air_folders_get(
        @McpDescription("true: return full session id arrays instead of sessionCount; default false.")
        include_sessions: Boolean? = null,
    ): String = withFolders { _, folders -> treeJson(folders, include_sessions == true) }

    @McpTool
    @McpDescription(
        "Applies changes to the user's folders, all or none, in one write that leaves a snapshot for undo. " +
        "Only apply what the user approved: first show a table of proposed changes and wait for ok; ask about every delete separately. " +
        "Folders are addressed by path (names joined by /, case-insensitive). changes is a JSON array applied in order: " +
        "{\"op\":\"create\",\"path\":\"shop/fixes\",\"dirs\":[...],\"plan\":true,\"canvas\":true} (dirs, plan, canvas optional; parent must exist; no nested plans), " +
        "{\"op\":\"add_plan\",\"path\":\"...\"}, {\"op\":\"add_canvas\",\"path\":\"...\"}, " +
        "{\"op\":\"bind\",\"path\":\"...\",\"dir\":\"...\"}, {\"op\":\"unbind\",\"dir\":\"...\"}, " +
        "{\"op\":\"set_workdir\",\"path\":\"...\",\"dir\":\"...\"} (null clears), " +
        "{\"op\":\"rename\",\"path\":\"...\",\"name\":\"...\"}, {\"op\":\"move\",\"path\":\"...\",\"to\":\"...\",\"index\":0} (to null is top level), " +
        "{\"op\":\"delete\",\"path\":\"...\"}, {\"op\":\"assign\",\"session\":\"<id>\",\"path\":\"...\"} (path null unfiles). " +
        "Returns a compact summary by default; pass full true for the full folder tree.",
    )
    suspend fun my_air_folders_apply(
        @McpDescription("The JSON array of changes.") changes: String,
        @McpDescription("true: return the full folder tree instead of a compact summary; default false.") full: Boolean? = null,
    ): String = withFolders { service, _ ->
        val scanned = service.sessions.map { it.id }.toSet()
        val projects = service.sessions.map { it.cwd.toString() }.toSet()
        val canvases = CanvasService.getInstance()
        lateinit var applied: FolderChanges.Applied
        val count = try {
            JsonParser.parseString(changes).takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0
        } catch (_: Exception) { 0 }
        service.updateFolders(ChangeSource.MCP) {
            FolderChanges.apply(it, changes, scanned, projects, ReviewService.getInstance().onDiskIds, canvases.onDiskIds, bots = BotService.getInstance().onDiskIds).also { a -> applied = a }.folders
        }
        // After the structure, unlike New Canvas: a refused change list then leaves no canvas.json that add_canvas made for an existing folder.
        applied.canvases.forEach { canvases.create(it, Canvas(null, 1, emptyList())) }
        if (full == true) treeJson(service.folders) else foldersApplyJson(count, applied.canvases, service.folders)
    }

    @McpTool
    @McpDescription(
        "Reads one plan (by plan path) or the plans of a directory (by dir) as JSON. At least one of plan or dir must be given. " +
            "Use compact true for an overview without descriptions/questions/decisions/evidence; filter with status (open, pending, in_progress, waiting, blocked, done, canceled), " +
            "milestone (M<n>) or task (T<n>, returns that task alone with its description and sessions).",
    )
    suspend fun my_air_plan_get(
        @McpDescription("A directory of the project, normally the session's working directory; optional when plan is given.") dir: String? = null,
        @McpDescription("Exact plan folder path, e.g. shop-cloud/mcp-orchestrator; skips scanning other plans in dir.") plan: String? = null,
        @McpDescription("true: omit descriptions, constraints, decisions and evidence (returns counts/summaries); default false.") compact: Boolean? = null,
        @McpDescription("Filter tasks by status: open (not done/canceled) or a status label (pending, in_progress, waiting, blocked, done, canceled).") status: String? = null,
        @McpDescription("Filter to one milestone id, e.g. M371.") milestone: String? = null,
        @McpDescription("Return only this task id (e.g. T385) with its milestone, description and sessions; requires plan or a single matching plan.") task: String? = null,
    ): String = withFolders { service, folders ->
        require(plan != null || dir != null) { "give at least one of 'plan' or 'dir'" }
        val zone = ZoneId.systemDefault()
        val managers = PlanFiles.getInstance().store.read()
        val isCompact = compact == true
        if (plan != null) {
            val folder = requireNotNull(folders.findByPath(plan)?.takeIf { it.plan != null }) { "no plan folder at '$plan'" }
            folders.planJson(folder, service.sessions, service.live, managers, zone, isCompact, status, milestone, task)
        } else {
            val matched = planFolders(folders, dir!!)
            if (task != null) {
                val folder = matched.singleOrNull { f -> f.plan?.tasks()?.any { it.id == task } == true }
                    ?: throw IllegalArgumentException("no plan under '$dir' holds task '$task'")
                folders.planJson(folder, service.sessions, service.live, managers, zone, isCompact, status, milestone, task)
            } else {
                folders.plansJson(matched, service.sessions, service.live, managers, zone, isCompact, status, milestone, null)
            }
        }
    }

    @McpTool
    @McpDescription(
        "Changes one plan, all or none, in one write that leaves a snapshot for undo. " +
            "Add tasks and update status/next freely; delete or move milestones/tasks/sections only after the user agreed. " +
            "changes is a JSON array applied in order: " +
            "{\"op\":\"set_description\",\"description\":\"...\"} (ideal state, Markdown; null clears), " +
            "{\"op\":\"add_milestone\",\"title\":\"...\",\"description\":\"...\",\"index\":0}, " +
            "{\"op\":\"add_task\",\"milestone\":\"M1\",\"title\":\"...\",\"description\":\"...\",\"index\":0,\"dependsOn\":[\"T2\"],\"refs\":[\"PR #128\"]}, " +
            "{\"op\":\"update\",\"id\":\"T4\",\"title\":\"...\",\"description\":\"...\",\"status\":\"waiting\",\"next\":\"...\",\"dependsOn\":[...],\"refs\":[...]} (milestone takes title, description, status open|done), " +
            "{\"op\":\"move\",\"id\":\"T4\",\"milestone\":\"M2\",\"index\":0}, {\"op\":\"delete\",\"id\":\"T4\"}, " +
            "{\"op\":\"set_constraints\",\"constraints\":\"...\"}, " +
            "{\"op\":\"add_question\",\"text\":\"...\",\"session\":\"<id>\",\"options\":[\"...\"]} (Q<n>, open question for the user; options optional suggested answers), " +
            "{\"op\":\"add_decision\",\"text\":\"...\",\"session\":\"<id>\"} (D<n>, status active), " +
            "{\"op\":\"add_requirement\",\"text\":\"...\",\"eval\":\"assert|code|questions|judge\",\"tasks\":[\"T2\"],\"index\":0}, " +
            "{\"op\":\"add_evidence\",\"id\":\"R1\",\"evidence\":\"test <Class> › <name>|commit <sha>|checked: ...|not done: ...\"}, " +
            "{\"op\":\"set_review\",\"status\":\"not_done|in_progress|done\",\"commit\":\"<sha>\"}, " +
            "{\"op\":\"add_blocker\",\"text\":\"...\"}. " +
            "update/delete accept R<n>, D<n> (text, status active|revoked), Q<n> (text, resolved, options), B<n> (text, resolved) too. " +
            "Returns a compact report (progress, created/updated/deleted ids) by default; pass full true for the whole plan.",
    )
    suspend fun my_air_plan_apply(
        @McpDescription("The plan's folder path, as my_air_plan_get gives it.") plan: String,
        @McpDescription("The JSON array of changes.") changes: String,
        @McpDescription("true: return the full plan JSON instead of a compact report; default false.") full: Boolean? = null,
    ): String = withFolders { service, folders ->
        val id = requireNotNull(folders.findByPath(plan)?.takeIf { it.plan != null }) { "no plan folder at '$plan'" }.id
        lateinit var report: PlanChanges.Report
        service.updateFolders(ChangeSource.MCP) { PlanChanges.applyWithReport(it, id, changes, LocalDate.now()).also { r -> report = r }.folders }
        val updatedFolder = checkNotNull(service.folders.find(id))
        if (full == true) service.folders.planJson(updatedFolder, service.sessions, service.live, PlanFiles.getInstance().store.read(), ZoneId.systemDefault())
        else service.folders.planApplyJson(updatedFolder, report)
    }

    @McpTool
    @McpDescription(
        "Makes another session the manager of a plan: the session the plan's tab shows beside the plan, told that it manages it. " +
            "Call it only when the user asked for it in this conversation. To move a manager to another directory, start a " +
            "session there with my_air_session_start (folder: the plan's path) and pass its id here. The session must not " +
            "manage a plan already, nor run outside this IDE or as a background job. It is filed in the plan folder and shows in " +
            "the plan's tab, opened here, its own tab closing while its process runs on there; the previous manager's process " +
            "runs on without a tab until it is idle, so the previous manager may call this itself. In a Claude project a session " +
            "that runs already gets thread reports only after its next start; the plan's tab offers it. my_air_history_restore does " +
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
            val message = planPrompt(filed, checkNotNull(filed.find(folder.id)), null, MyAirSettings.getInstance().briefs, manager = true) +
                ProjectsService.getInstance().coordinatorPrompt(folder.id).orEmpty()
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
            managedCanvasFolder(CanvasService.getInstance().canvases, session)?.let(folders::pathOf),
            managedBotFolder(BotService.getInstance().bots, session)?.let(folders::pathOf), folders::pathOf,
        )
        require(refusal == null) { refusal!! }
        return Handover(tab, running, PlanManager(session, running?.cwd ?: scanned!!.cwd, running?.project ?: scanned!!.project, running?.profile?.name ?: scanned!!.profile))
    }

    @McpTool
    @McpDescription(
        "Snapshots newest first, each taken just before a change: name, taken, source (ui, auto, mcp, brief, restore) and counts. " +
        "Pass plan (a plan folder path) to list per-plan snapshots instead of global folder-structure snapshots.",
    )
    suspend fun my_air_history_list(
        @McpDescription("Optional plan folder path, e.g. shop-cloud/mcp-orchestrator, to list snapshots of that plan alone.")
        plan: String? = null,
    ): String = withFolders { service, folders ->
        if (plan == null) service.history.toJson { id -> service.planFiles.read(id) }
        else {
            val id = requireNotNull(folders.findByPath(plan)?.takeIf { it.plan != null }) { "no plan folder at '$plan'" }.id
            service.planFiles.historyJson(id)
        }
    }

    @McpTool
    @McpDescription(
        "Restores a snapshot from my_air_history_list (snapshotting the replaced version first). " +
        "With plan given, restores ONLY that single plan without touching other plans or folders (keeping higher id counters). " +
        "Without plan, replaces the whole folder structure. Ask the user before restoring.",
    )
    suspend fun my_air_history_restore(
        @McpDescription("The snapshot's name.") name: String,
        @McpDescription("Optional plan folder path to restore only that plan from its per-plan history.") plan: String? = null,
    ): String = withFolders { service, folders ->
        if (plan != null) {
            val id = requireNotNull(folders.findByPath(plan)?.takeIf { it.plan != null }) { "no plan folder at '$plan'" }.id
            val restoredPlan = try {
                service.planFiles.readHistory(id, name)
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: Exception) {
                throw IllegalArgumentException("snapshot '$name' is not a valid plan: ${e.message}", e)
            }
            service.updateFolders(ChangeSource.RESTORE) { it.restorePlan(id, restoredPlan) }
            val updated = checkNotNull(service.folders.find(id))
            service.folders.planApplyJson(updated, PlanChanges.Report(service.folders, emptyList(), listOf("restored:$name"), emptyList()))
        } else {
            val restored = try {
                SessionFolders.parse(service.history.read(name)) { id -> service.planFiles.read(id) }
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: Exception) {
                throw IllegalArgumentException("snapshot '$name' is not a valid structure: ${e.message}", e)
            }
            service.updateFolders(ChangeSource.RESTORE) { it.restore(restored) }
            treeJson(service.folders)
        }
    }

    /** The folder tree of [folders] with its review and canvas folders marked; on the EDT, where both services keep their state. */
    private fun treeJson(folders: SessionFolders, includeSessions: Boolean = false) =
        folders.treeJson(ReviewService.getInstance().reviews.keys, CanvasService.getInstance().canvases.keys, includeSessions, BotService.getInstance().bots.keys)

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
