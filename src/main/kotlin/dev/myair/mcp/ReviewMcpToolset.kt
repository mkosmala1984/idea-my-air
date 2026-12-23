package dev.myair.mcp

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import com.intellij.openapi.application.EDT
import dev.myair.MyAirSettings
import dev.myair.actions.Git
import dev.myair.actions.GitFailure
import dev.myair.bots.BotService
import dev.myair.canvas.CanvasService
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.review.ReviewChanges
import dev.myair.review.ReviewGit
import dev.myair.review.ReviewService
import dev.myair.review.baseProblem
import dev.myair.review.buildQuickReviewPreflight
import dev.myair.review.quickReviewClaudeArgs
import dev.myair.review.quickReviewTabTitle
import dev.myair.review.readGit
import dev.myair.review.reviewApplyJson
import dev.myair.review.reviewJson
import dev.myair.review.reviewStartJson
import dev.myair.review.storeBase
import dev.myair.reviewview.ReviewOpener
import dev.myair.reviewview.reviewFolderName
import dev.myair.reviewview.reviewParent
import dev.myair.reviewview.reviewWorkTree
import dev.myair.service.ActiveSession
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.BranchReview
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.EFFORTS
import dev.myair.store.Homes
import dev.myair.store.PlanManager
import dev.myair.store.ProfileStore
import dev.myair.store.QuickReviewConfigStore
import dev.myair.store.ReviewProfileStore
import dev.myair.store.parseReviewProfilesInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

private val COMMIT = Regex("[0-9a-f]{7,40}")

/** Lets the manager of a review folder read and change the review, and a reviewer run report its findings. */
@Suppress("FunctionName")
class ReviewMcpToolset : McpToolset {
    // The default is experimental, which may hide the tools.
    override fun isExperimental() = false

    @McpTool
    @McpDescription(
        "Creates a new My Air review folder for a local git branch and opens its review tab, which starts the review's " +
            "manager session beside the review panel. Start one only when the user asked for it in this conversation. " +
            "Reuses the branch's existing worktree (or main checkout) when it holds the branch, else creates a review worktree. " +
            "Returns JSON with id (folder id), folder (path), branch, base, dir (worktree), optional pr and plan, and manager " +
            "(id, cwd, project, profile).",
    )
    suspend fun my_air_review_start(
        @McpDescription("The local git branch to review.") branch: String,
        @McpDescription("A directory inside the git repository; defaults to the IDE project's directory.") dir: String? = null,
        @McpDescription("The branch or commit to review against; defaults to the branch's stored base or repository default.") base: String? = null,
        @McpDescription("Optional pull request number (positive integer).") pr: Int? = null,
        @McpDescription(
            "Optional folder path where the review is created from (such as shop or a plan folder path); " +
                "when it lies in a plan folder, the review is placed beside that plan and linked to it.",
        )
        place: String? = null,
        @McpDescription("Profile name for the review's manager session; default: default.") profile: String? = null,
    ): String {
        val project = currentCoroutineContext().project
        val (dirHint, placeId, sessionProfile, worktreesSetting) = withContext(Dispatchers.EDT) {
            val sessions = ClaudeSessionsService.getInstance()
            sessions.foldersError?.let { throw McpExpectedError("Cannot read ${sessions.structureFile}: $it") }
            try {
                require(branch.isNotBlank()) { "branch cannot be blank" }
                require(pr == null || pr > 0) { "pr must be a positive number, got $pr" }
                val resolvedPlace = place?.let {
                    requireNotNull(sessions.folders.findByPath(it)) { "no folder '$it'" }.id
                }
                val resolvedDir = dir?.let(Path::of) ?: projectBase(project)
                val resolvedProfile = ProfileStore.getInstance().byName(profile ?: DEFAULT_PROFILE)
                StartPrep(resolvedDir, resolvedPlace, resolvedProfile, MyAirSettings.getInstance().worktreesDir)
            } catch (e: IllegalArgumentException) {
                throw McpExpectedError(e.message ?: e.toString())
            }
        }
        val (worktree, resolvedBase, main) = try {
            withContext(Dispatchers.IO) {
                val wt = reviewWorkTree(dirHint, branch, worktreesSetting)
                val b = base ?: Git.baseOf(wt)
                if (base != null) {
                    val probe = BranchReview(branch, b, wt, pr, null, null, null, emptyList(), emptyList(), emptyList(), emptyList(), emptyMap())
                    baseProblem(probe)?.let { throw McpExpectedError("base $b refused: $it") }
                }
                Triple(wt, b, Git.mainCheckout(wt))
            }
        } catch (e: McpExpectedError) {
            throw e
        } catch (e: GitFailure) {
            throw McpExpectedError(e.message ?: e.toString())
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: e.toString())
        }
        return withContext(Dispatchers.EDT) {
            try {
                val service = ClaudeSessionsService.getInstance()
                val reviews = ReviewService.getInstance().reviews.keys
                val canvases = CanvasService.getInstance().canvases.keys
                val bots = BotService.getInstance().bots.keys
                val target = reviewParent(service.folders, reviews, placeId, canvases, bots)
                val id = UUID.randomUUID().toString()
                val manager = PlanManager(UUID.randomUUID().toString(), worktree, main, sessionProfile.name)
                val review = BranchReview(branch, resolvedBase, worktree, pr, target.plan, manager, null, emptyList(), emptyList(), emptyList(), emptyList(), emptyMap())
                ReviewService.getInstance().create(id, review)
                service.updateFolders(ChangeSource.MCP) { structure ->
                    check(reviewParent(structure, reviews, placeId, canvases, bots) == target) { "the place of the review of $branch changed meanwhile" }
                    structure.createFolder(target.parent, id, reviewFolderName(structure, target.parent, branch)).assign(manager.session, id)
                }
                ReviewOpener.open(project, id)
                reviewStartJson(service.folders, id, review)
            } catch (e: IllegalArgumentException) {
                throw McpExpectedError(e.message ?: e.toString())
            } catch (e: IllegalStateException) {
                throw McpExpectedError(e.message ?: e.toString())
            }
        }
    }

    private data class StartPrep(
        val dirHint: Path,
        val placeId: String?,
        val profile: dev.myair.store.Profile,
        val worktreesSetting: String,
    )

    @McpTool
    @McpDescription(
        "The review of a My Air review folder as JSON: folder (its path), branch, base, dir (the work tree under review), " +
            "pr (the pull request number or null), plan (the path of the linked plan's folder, which my_air_plan_apply takes and " +
            "whose review and blockers follow this review, or null), manager (the session managing the review: session, cwd, project; or null), summary (Markdown or null), " +
            "chapters (the explanation File Lenses: title, text in Markdown, files, optional ranges [{file, start, end}]), viewed (repository-relative paths marked viewed by the user), " +
            "uncategorized (changed paths not covered by any chapter, null without git), coverage ({total, viewed, unexplained, percent}, null without git), runs (reviewer runs: id W<n>, reviewer, session, " +
            "job, range (the git range it reviews), started, reported (when it reported, or null), commit (the commit it reported on, " +
            "or null), status: running, waiting (its job needs input), stopped (its job is idle without a report), reported or failed " +
            "(its job ended without a report)), findings (id F<n>, file, category, " +
            "line (of its newest report), severity (the highest of its reports: blocker, major, minor or nit), reports (run, reviewer, " +
            "commit, line, severity, summary, failure_scenario), state (open, accepted, rejected, fixed or posted), reason (why rejected), " +
            "fixCommit (the commit that fixed it), comment (the pull request comment id it was posted as), maybe_fixed (true when the " +
            "work tree changed a line of its file within 3 lines of it since its newest report's commit; the state is not changed)), " +
            "questions (for the author: id Q<n>, text, reviewer, resolved, run), reviewed (the commit of the newest reported run or null), " +
            "head (HEAD of dir), since_reviewed (commits HEAD is past reviewed, null when unknown), merge_base (of base and HEAD), " +
            "range (merge_base..head, what a Whole branch run reviews) with its commits and files, stored_base (branch.<branch>.myAirBase " +
            "or null; the review's base wins over it) and git_error (why git could not be read, else null; head, since_reviewed and " +
            "maybe_fixed are then empty; merge_base, range, commits and files are also null while the base leaves nothing to review).",
    )
    suspend fun my_air_review_get(
        @McpDescription("The review folder's id, or its path, names joined by /, such as shop/Review: feature-x; an id is looked up first.") folder: String,
    ): String =
        reviewJsonOf(folder) { service, id -> service.review(id) }

    @McpTool
    @McpDescription(
        "Changes the review of a My Air review folder, all or none. Change the state of a finding only on the user's word. " +
            "changes is a JSON array applied in order: " +
            "{\"op\":\"set_summary\",\"text\":\"...\"} (the branch's summary, Markdown; null clears it), " +
            "{\"op\":\"set_chapters\",\"chapters\":[{\"title\":\"...\",\"text\":\"...\",\"files\":[\"src/a.kt\"],\"ranges\":[{\"file\":\"src/a.kt\",\"start\":10,\"end\":42}]}]} (replaces the " +
            "explanation File Lenses: chapters in reading order, text Markdown, files repository-relative paths, optional 1-based inclusive line ranges), " +
            "{\"op\":\"set_viewed\",\"files\":[\"src/a.kt\"],\"viewed\":true} (marks files viewed or unviewed in review coverage), " +
            "{\"op\":\"set_pr\",\"pr\":123} (the pull request number; null clears it), " +
            "{\"op\":\"set_base\",\"base\":\"origin/main\"} (the branch or commit the branch is reviewed against: changes, the " +
            "explanation's diff and new reviewer runs count from its merge base with HEAD; refused when git in the review's work " +
            "tree cannot count from it or it already holds every commit of HEAD; an accepted base is also stored as the branch's " +
            "branch.<branch>.myAirBase; runs already started keep their range), " +
            "{\"op\":\"set_state\",\"id\":\"F3\",\"state\":\"rejected\",\"reason\":\"...\",\"commit\":\"abc1234\",\"comment\":\"...\"} " +
            "(state open, accepted, rejected, fixed or posted; rejected needs reason, fixed needs commit (the fixing commit), posted " +
            "needs comment (the pull request comment id); reason, commit and comment are optional otherwise, and one left out or null " +
            "is cleared), " +
            "{\"op\":\"add_question\",\"text\":\"...\",\"reviewer\":\"...\"} (Q<n>, a question for the author; reviewer optional), " +
            "{\"op\":\"resolve_question\",\"id\":\"Q2\"}. An unknown op or field fails naming the change. Returns a compact summary by default; pass full true for the full review.",
    )
    suspend fun my_air_review_apply(
        @McpDescription("The review folder's id or path, as for my_air_review_get.") folder: String,
        @McpDescription("The JSON array of changes.") changes: String,
        @McpDescription("true: return the full review with git facts instead of a compact summary; default false.") full: Boolean? = null,
    ): String {
        // A new base is checked against git off the EDT first and stored as the branch's myAirBase (storeBase), so a
        // review is never stored against a base git cannot count from.
        val (before, after) = withReview(folder) { service, id -> service.review(id).let { it to ReviewChanges.apply(it, changes) } }
        val newBase = after.base != before.base
        if (newBase) withContext(Dispatchers.IO) { storeBase(before, after.base) }?.let { throw McpExpectedError("base ${after.base} refused: $it") }
        val count = try { JsonParser.parseString(changes).takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0 } catch (_: Exception) { 0 }
        if (full == true) return reviewJsonOf(folder) { service, id -> service.update(id) { ReviewChanges.apply(it, changes) }.also { if (newBase) ActiveSession.baseStored() } }
        return withReview(folder) { service, id ->
            val updated = service.update(id) { ReviewChanges.apply(it, changes) }.also { if (newBase) ActiveSession.baseStored() }
            reviewApplyJson(ClaudeSessionsService.getInstance().folders, id, updated, count)
        }
    }

    @McpTool
    @McpDescription(
        "Records the report of a reviewer run of a My Air review folder: call it exactly once, at the end of the review, with " +
            "the folder and run the reviewer's prompt named. A second report of the same run replaces its first, findings and " +
            "questions; nothing is recorded when any part is invalid. Each finding joins a finding of the review in the same file " +
            "and category at most 3 lines away that no other finding of this report joined, else becomes a new one. Returns how many findings and questions were recorded.",
    )
    suspend fun my_air_review_report(
        @McpDescription("The review folder's id, as the reviewer's prompt names it (a path is taken too).") folder: String,
        @McpDescription("The run id the reviewer's prompt names, such as W3.") run: String,
        @McpDescription("The commit reviewed: the end of the run's range, as the reviewer's prompt names it; any other is refused.") commit: String,
        @McpDescription(
            "JSON array of findings, [] when there are none, each {\"file\": repository-relative path, \"line\": line number in " +
                "the reviewed commit, \"category\": a short kind such as bug, security or performance, \"severity\": blocker, major, " +
                "minor or nit, \"summary\": one line, \"failure_scenario\": how it fails, step by step}; file, category and summary " +
                "on one line, all fields required.",
        )
        findings: String,
        @McpDescription("JSON array of strings, questions for the branch's author; [] when there are none.") questions: String,
    ): String = withReview(folder) { service, id ->
        require(COMMIT.matches(commit)) { "commit must be 7 to 40 lowercase hex characters, got '$commit'" }
        val review = service.update(id) { ReviewChanges.report(it, run, commit, findings, questions, Instant.now()) }
        val reported = review.findings.count { f -> f.reports.any { it.run == run } }
        "ok, run $run recorded: $reported findings, ${review.questions.count { it.run == run }} questions"
    }

    @McpTool
    @McpDescription(
        "Reads My Air reviewer profiles (~/.my-air/review-profiles.json) as JSON: file (the absolute path to the " +
            "configuration file) and profiles (array of {name, reviewers: [{name, prompt, model?, effort?, profile?}]}).",
    )
    suspend fun my_air_review_profiles_get(): String = withContext(Dispatchers.IO) {
        val store = ReviewProfileStore.INSTANCE
        val profiles = store.read().getOrElse { e ->
            throw McpExpectedError("Cannot read ${store.file}: ${e.message ?: e}")
        }
        GsonBuilder().disableHtmlEscaping().create().toJson(mapOf("file" to store.file.toString(), "profiles" to profiles))
    }

    @McpTool
    @McpDescription(
        "Replaces My Air reviewer profiles in ~/.my-air/review-profiles.json, all or none; call only when the user asked " +
            "to change reviewer profiles. Takes either a JSON array of profiles or {\"profiles\":[...]}, where each profile " +
            "has name and reviewers ([{name, prompt, model?, effort?, profile?}]); effort is low, medium, high, xhigh or max, " +
            "and profile (when set) must name an existing Claude profile. Reviewer prompts may use template placeholders " +
            "{{range}}, {{branch}}, {{base}}, {{mergeBase}}, {{head}}, {{pr}}, {{dir}}, {{folderId}}, {{run}}, {{commits}}, {{files}} " +
            "expanded at run start. Read current profiles first with " +
            "my_air_review_profiles_get so untouched profiles are preserved. Returns JSON with file, saved profile count, " +
            "and total reviewer count.",
    )
    suspend fun my_air_review_profiles_set(
        @McpDescription("JSON array of reviewer profiles or {\"profiles\":[...]}.") profiles: String,
    ): String {
        val store = ReviewProfileStore.INSTANCE
        val parsed = try {
            val list = parseReviewProfilesInput(profiles, store.file)
            val listed = ProfileStore.getInstance().all().map { it.name }.toSet()
            for (p in list) {
                for (r in p.reviewers) {
                    if (r.profile != null && r.profile !in listed) {
                        throw IllegalArgumentException("reviewer ${r.name} in profile ${p.name} names unknown Claude profile '${r.profile}' (available: ${listed.sorted().joinToString(", ")})")
                    }
                }
            }
            list
        } catch (e: Exception) {
            throw McpExpectedError(e.message ?: e.toString())
        }
        try {
            withContext(Dispatchers.IO) { store.write(parsed) }
        } catch (e: Exception) {
            throw McpExpectedError("Cannot save ${store.file}: ${e.message ?: e}")
        }
        withContext(Dispatchers.EDT) { ReviewService.getInstance().notifyProfilesChanged() }
        val reviewers = parsed.sumOf { it.reviewers.size }
        return GsonBuilder().disableHtmlEscaping().create().toJson(mapOf(
            "file" to store.file.toString(),
            "saved" to parsed.size,
            "reviewers" to reviewers,
        ))
    }

    @McpTool
    @McpDescription(
        "Starts a lightweight Quick Review session for a git branch without creating a review folder. " +
            "Runs a deterministic pre-flight noise filter, then opens one conductor session that delegates to 2-3 hidden " +
            "background reviewer subagents, synthesizes top evidence-backed findings, and proposes deterministic prevention rules. " +
            "Start one only when the user asked for it.",
    )
    suspend fun my_air_quick_review(
        @McpDescription("Git branch to review; defaults to the currently checked-out branch.") branch: String? = null,
        @McpDescription("Base branch or commit to review against; defaults to the branch's stored base or repository default.") base: String? = null,
        @McpDescription("A directory inside the git repository; defaults to the IDE project's directory.") dir: String? = null,
        @McpDescription("Optional pull request number (positive integer).") pr: Int? = null,
        @McpDescription("Optional PR goal or ticket context for the completeness check.") context: String? = null,
        @McpDescription("Optional model override for the conductor session (e.g. opus, sonnet).") model: String? = null,
        @McpDescription("Optional effort override for the conductor session (low, medium, high, xhigh, max).") effort: String? = null,
        @McpDescription("Claude Code profile name for the conductor session; default: default.") profile: String? = null,
    ): String {
        val project = currentCoroutineContext().project
        val (dirHint, sessionProfile, worktreesSetting) = withContext(Dispatchers.EDT) {
            try {
                require(pr == null || pr > 0) { "pr must be a positive number, got $pr" }
                require(effort == null || effort in EFFORTS) { "effort must be one of $EFFORTS, got $effort" }
                val resolvedDir = dir?.let(Path::of) ?: projectBase(project)
                val resolvedProfile = ProfileStore.getInstance().byName(profile ?: DEFAULT_PROFILE)
                Triple(resolvedDir, resolvedProfile, MyAirSettings.getInstance().worktreesDir)
            } catch (e: IllegalArgumentException) {
                throw McpExpectedError(e.message ?: e.toString())
            }
        }
        val prepared = try {
            withContext(Dispatchers.IO) {
                val resolvedBranch = branch?.trim()?.ifEmpty { null }
                    ?: Git.headBranch(dirHint)
                    ?: throw IllegalArgumentException("Could not determine current branch in $dirHint; specify 'branch'.")
                val worktree = reviewWorkTree(dirHint, resolvedBranch, worktreesSetting)
                val resolvedBase = base?.trim()?.ifEmpty { null } ?: Git.baseOf(worktree)
                val main = Git.mainCheckout(worktree)
                val config = QuickReviewConfigStore.INSTANCE.read()
                    .getOrElse { throw IllegalArgumentException("Cannot read ${QuickReviewConfigStore.INSTANCE.file}: ${it.message}") }
                val preflight = buildQuickReviewPreflight(worktree, resolvedBranch, resolvedBase, pr, context, config.filterNoise)
                val args = quickReviewClaudeArgs(
                    config = config,
                    preflight = preflight,
                    promptDir = Homes.myAir.resolve("prompts"),
                    modelOverride = model,
                    effortOverride = effort,
                )
                QuickReviewPrep(worktree, main, resolvedBranch, resolvedBase, preflight, args, config.reviewers.filter { it.enabled }.map { it.name })
            }
        } catch (e: GitFailure) {
            throw McpExpectedError(e.message ?: e.toString())
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: e.toString())
        }
        val sessionId = UUID.randomUUID().toString()
        withContext(Dispatchers.EDT) {
            ClaudeSessionOpener.startNew(
                project = project,
                sessionProject = prepared.main,
                cwd = prepared.worktree,
                id = sessionId,
                args = prepared.args,
                profile = sessionProfile,
                title = quickReviewTabTitle(prepared.branch, pr),
            )
        }
        return GsonBuilder().disableHtmlEscaping().create().toJson(mapOf(
            "sessionId" to sessionId,
            "branch" to prepared.branch,
            "base" to prepared.base,
            "dir" to prepared.worktree.toString(),
            "pr" to pr,
            "signalFiles" to prepared.preflight.signalFiles.size,
            "noiseFiles" to prepared.preflight.noiseFiles.size,
            "reviewers" to prepared.reviewers,
        ))
    }

    private data class QuickReviewPrep(
        val worktree: Path,
        val main: Path,
        val branch: String,
        val base: String,
        val preflight: dev.myair.review.QuickReviewPreflight,
        val args: List<String>,
        val reviewers: List<String>,
    )

    /** [reviewJson] of the review [block] returns for the folder [folder] names, its git read now, off the EDT. */
    private suspend fun reviewJsonOf(folder: String, block: (ReviewService, String) -> BranchReview): String {
        val (json, review) = withReview(folder) { service, id ->
            val review = block(service, id)
            val structure = ClaudeSessionsService.getInstance().folders
            val jobs = service.liveJobs
            { git: ReviewGit -> reviewJson(structure, id, review, git, jobs) } to review
        }
        return json(withContext(Dispatchers.IO) { readGit(review) })
    }

    /**
     * Runs [block] on the EDT with the review folder [folder] names, a folder id or else a path; a folder that is no
     * review, an unreadable review or an input error reaches the agent with its message.
     */
    private suspend fun <T> withReview(folder: String, block: (ReviewService, String) -> T): T = withContext(Dispatchers.EDT) {
        val sessions = ClaudeSessionsService.getInstance()
        sessions.foldersError?.let { throw McpExpectedError("Cannot read ${sessions.structureFile}: $it") }
        try {
            val service = ReviewService.getInstance()
            val id = (sessions.folders.find(folder) ?: sessions.folders.findByPath(folder))?.id?.takeIf { it in service.reviews }
                ?: throw IllegalArgumentException("no review folder '$folder'")
            service.reviews.getValue(id).onFailure { throw IllegalArgumentException("the review '$folder' cannot be read: ${it.message}", it) }
            block(service, id)
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: e.toString())
        }
    }
}
