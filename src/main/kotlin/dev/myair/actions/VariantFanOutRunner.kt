package dev.myair.actions

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.awt.RelativePoint
import dev.myair.MyAirSettings
import dev.myair.canvas.CanvasService
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.folders.inReviewOrCanvas
import dev.myair.review.ReviewService
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.FanOutEntry
import dev.myair.store.FanOutKind
import dev.myair.store.FanOutRun
import dev.myair.store.FanOutStore
import dev.myair.store.Preset
import dev.myair.store.ProfileStore
import dev.myair.store.Variant
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * Launches [variants] (at least 2) of [preset] in parallel linked worktrees off the same base commit.
 * If [baseOverride] and [preset.base] are both null, opens [basePopup] at [where] once to choose the shared base.
 * Groups all launched sessions under a new folder in `SessionFolders`, records the batch in [FanOutStore],
 * and starts every tab immediately (`startImmediately = true`) so all variants run concurrently.
 */
fun startVariantFanOut(
    project: Project,
    preset: Preset,
    variants: List<Variant>,
    where: RelativePoint,
    prompt: String? = preset.prompt,
    branchPrefix: String? = null,
    baseOverride: String? = null,
    dirOverride: Path? = null,
) {
    require(variants.size >= 2) { "Variant fan-out requires at least 2 variants, got ${variants.size}." }
    val profile = presetProfile(preset, ProfileStore.getInstance()).getOrElse {
        Messages.showErrorDialog(project, it.message, "Cannot Start Variants")
        return
    }
    val dir = dirOverride ?: preset.dir(projectBase(project))
    val missing = preset.missingDirs(dir)
    if (missing.isNotEmpty()) {
        Messages.showErrorDialog(project, "Directories of \"${preset.name}\" no longer exist:\n${missing.joinToString("\n")}", "Cannot Start Variants")
        return
    }
    val effectivePrompt = prompt?.trim()?.ifEmpty { null }
    val fixedBase = baseOverride ?: preset.base

    background(project, "Reading branches", { Git.repo(dir) }) { repo ->
        fun launch(base: String) {
            val worktreesDir = MyAirSettings.getInstance().worktreesDir
            object : Task.Backgroundable(project, "Creating ${variants.size} variant worktrees") {
                private lateinit var plan: FanOutPlan

                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = false
                    val baseCommit = Git.resolveCommit(repo.mainRoot, base)
                    plan = planVariantFanOut(
                        preset = preset,
                        variants = variants,
                        mainRoot = repo.mainRoot,
                        worktreesDir = worktreesDir,
                        base = base,
                        baseCommit = baseCommit,
                        prompt = effectivePrompt,
                        branchPrefix = branchPrefix,
                        existingBranches = repo.branches,
                    )
                    createFanOutWorktrees(plan) { idx, total, spec ->
                        indicator.fraction = idx.toDouble() / total
                        indicator.text2 = "Creating worktree ${idx + 1}/$total (${spec.label})..."
                    }
                    indicator.fraction = 1.0
                }

                override fun onSuccess() {
                    rememberBase(repo, base)
                    val groupFolderId = createFanOutFolder(dir, plan)
                    val runRecord = FanOutRun(
                        id = plan.runId,
                        kind = FanOutKind.VARIANTS,
                        created = Instant.now(),
                        title = plan.title,
                        mainRoot = plan.mainRoot,
                        base = plan.base,
                        baseCommit = plan.baseCommit,
                        prompt = effectivePrompt,
                        folderId = groupFolderId,
                        entries = plan.specs.map { s ->
                            FanOutEntry(
                                sessionId = s.sessionId,
                                label = s.label,
                                model = s.variant.model,
                                effort = s.variant.effort,
                                worktreePath = s.worktreePath,
                                branch = s.branch,
                            )
                        },
                    )
                    ApplicationManager.getApplication().executeOnPooledThread {
                        runCatching { FanOutStore.INSTANCE.add(runRecord) }
                            .onFailure { err -> thisLogger().warn("Failed to record fan-out run ${plan.runId}", err) }
                    }
                    for ((idx, spec) in plan.specs.withIndex()) {
                        ClaudeSessionOpener.startNew(
                            project = project,
                            sessionProject = dir,
                            cwd = spec.worktreePath,
                            id = spec.sessionId,
                            args = spec.preset.claudeArgs(effectivePrompt),
                            folderId = null, // Already assigned together in createFanOutFolder.
                            profile = profile,
                            disabledMcpServers = preset.disabledMcpServers,
                            title = spec.initialTitle,
                            focus = idx == 0,
                            startImmediately = true,
                        )
                    }
                    NotificationGroupManager.getInstance()
                        .getNotificationGroup("My Air")
                        .createNotification(
                            "Variant Fan-Out Started",
                            "Launched ${plan.specs.size} variants (${plan.specs.joinToString(", ") { it.label }}) off ${plan.base}.",
                            NotificationType.INFORMATION,
                        )
                        .notify(project)
                }

                override fun onThrowable(error: Throwable) {
                    Messages.showErrorDialog(project, error.message ?: error.toString(), "Cannot Start Variants")
                }
            }.queue()
        }

        if (fixedBase != null) launch(fixedBase)
        else basePopup(
            "Base Branch for ${variants.size} Variants",
            baseChoices(repo.branches, repo.default, recentBases(repo.mainRoot)),
            ::launch,
        ).show(where)
    }
}

/**
 * Creates a grouping folder for [plan] under the project's bound folder (outside any plan, review, or canvas folder)
 * and files all [plan.specs] sessions into it atomically. Returns the new folder id, or null when folders are unreadable.
 */
private fun createFanOutFolder(projectDir: Path, plan: FanOutPlan): String? {
    val service = ClaudeSessionsService.getInstance()
    if (service.foldersError != null) return null
    val reviews = ReviewService.getInstance().reviews.keys
    val canvases = CanvasService.getInstance().canvases.keys
    val folderId = UUID.randomUUID().toString()
    service.updateFolders(ChangeSource.UI) { structure ->
        val bound = structure.projectFolder(projectDir)
        val parentId = bound?.let { b ->
            val chain = structure.ancestry(b.id)
            chain.lastOrNull { f -> structure.planFolderAt(f.id) == null && !inReviewOrCanvas(structure, reviews, canvases, f.id) }?.id
        }
        val siblings = structure.children(parentId).map { it.name }.toSet()
        val name = fanOutGroupFolderName(plan.title, siblings)
        plan.specs.fold(structure.createFolder(parentId, folderId, name)) { acc, spec ->
            acc.assign(spec.sessionId, folderId)
        }
    }
    return folderId
}
