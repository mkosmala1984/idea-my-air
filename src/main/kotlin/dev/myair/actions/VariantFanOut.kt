package dev.myair.actions

import dev.myair.prompt.modelLabel
import dev.myair.store.Preset
import dev.myair.store.Variant
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID
import kotlin.io.path.exists

/** One concrete variant target in a [FanOutPlan]. */
data class VariantSpec(
    val variant: Variant,
    val label: String,
    val slug: String,
    val branch: String,
    val worktreePath: Path,
    val sessionId: String,
    val initialTitle: String,
    val preset: Preset,
)

/** Validated, collision-free plan to create N parallel variant worktrees off one [baseCommit]. */
data class FanOutPlan(
    val runId: String,
    val title: String,
    val mainRoot: Path,
    val base: String,
    val baseCommit: String,
    val specs: List<VariantSpec>,
)

/** Compact filesystem/branch-safe slug for [variant], e.g. `opus-high`, `sonnet`, or `low`. */
fun variantSlug(variant: Variant): String {
    val parts = listOfNotNull(variant.model, variant.effort).map { dirName(it).lowercase() }
    check(parts.isNotEmpty()) { "variant $variant has neither model nor effort" }
    return parts.joinToString("-")
}

/** Short human-readable label for [variant], e.g. `Opus · High` or `claude-sonnet-4-5 · Low`. */
fun variantShortLabel(variant: Variant): String {
    val modelPart = variant.model?.let { modelLabel(it).removePrefix("Claude ") }
    val effortPart = variant.effort?.replaceFirstChar(Char::uppercase)
    return listOfNotNull(modelPart, effortPart).joinToString(" · ")
}

/**
 * Deterministic branch name for one [variant] in a fan-out off [base].
 * With [branchPrefix] (e.g. `ABC-1234-auth`), produces `<prefix>-<variantSlug>`;
 * otherwise `<baseSlug>-<date>-<runId4>-<variantSlug>`.
 */
fun fanOutBranchName(
    base: String,
    date: LocalDate,
    runId: String,
    branchPrefix: String?,
    variant: Variant,
): String {
    val slug = variantSlug(variant)
    val prefix = branchPrefix?.trim()?.takeIf { it.isNotEmpty() }
    return if (prefix != null) "$prefix-$slug" else "${dirName(base)}-$date-${runId.take(4)}-$slug"
}

/** Initial editor tab title before the session writes its first transcript title. */
fun fanOutInitialTitle(baseTitle: String, variant: Variant): String {
    val clean = baseTitle.lineSequence().first().trim().take(36).trimEnd()
    val head = if (clean.isEmpty()) "Variant" else clean
    return "$head · ${variantShortLabel(variant)}"
}

/** Folder name for grouping a fan-out's sessions under a parent folder in `SessionFolders`, avoiding sibling collisions. */
fun fanOutGroupFolderName(title: String, existingSiblingNames: Set<String>): String {
    val sanitized = title.replace('/', '-').replace(Regex("\\s+"), " ").trim().take(40).trimEnd().ifEmpty { "Fan-Out" }
    val baseName = "Variants: $sanitized"
    val lowerTaken = existingSiblingNames.mapTo(HashSet()) { it.lowercase() }
    return (sequenceOf(baseName) + generateSequence(2) { it + 1 }.map { "$baseName ($it)" })
        .first { it.lowercase() !in lowerTaken }
}

/**
 * Builds and validates a [FanOutPlan] for launching [variants] in parallel worktrees off [base] / [baseCommit].
 * Fails before any git write when fewer than 2 unique variants are given, or when any target branch or worktree path
 * collides with [existingBranches] or [pathExists].
 */
fun planVariantFanOut(
    preset: Preset,
    variants: List<Variant>,
    mainRoot: Path,
    worktreesDir: String,
    base: String,
    baseCommit: String,
    prompt: String?,
    branchPrefix: String?,
    existingBranches: Collection<String>,
    date: LocalDate = LocalDate.now(),
    runId: String = UUID.randomUUID().toString(),
    nextSessionId: () -> String = { UUID.randomUUID().toString() },
    pathExists: (Path) -> Boolean = { it.exists() },
): FanOutPlan {
    require(variants.size >= 2) { "Variant fan-out requires at least 2 variants, got ${variants.size}." }
    require(variants.toSet().size == variants.size) { "Variant fan-out contains duplicate variants." }
    val baseTitle = prompt?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(40) ?: preset.name
    val existingLocal = existingBranches.toSet()

    val specs = variants.map { variant ->
        val slug = variantSlug(variant)
        val branch = fanOutBranchName(base, date, runId, branchPrefix, variant)
        val wtPath = worktreePath(mainRoot, worktreesDir, dirName(branch))
        val sessionPreset = if (preset.variants.isNotEmpty() && variant in preset.variants) {
            preset.withVariant(variant)
        } else {
            preset.copy(model = variant.model, effort = variant.effort, variants = emptyList())
        }.copy(worktree = true, base = base)
        VariantSpec(
            variant = variant,
            label = variantShortLabel(variant),
            slug = slug,
            branch = branch,
            worktreePath = wtPath,
            sessionId = nextSessionId(),
            initialTitle = fanOutInitialTitle(baseTitle, variant),
            preset = sessionPreset,
        )
    }

    val branchCollisions = specs.map { it.branch }.filter { it in existingLocal }
    require(branchCollisions.isEmpty()) { "Target branch(es) already exist: ${branchCollisions.joinToString()}." }
    require(specs.map { it.branch }.toSet().size == specs.size) { "Generated duplicate branch names for variants." }

    val pathCollisions = specs.map { it.worktreePath }.filter(pathExists)
    require(pathCollisions.isEmpty()) { "Worktree path(s) already exist: ${pathCollisions.joinToString()}." }

    return FanOutPlan(runId, baseTitle, mainRoot, base, baseCommit, specs)
}

/**
 * Creates all worktrees of [plan] off the exact same [FanOutPlan.baseCommit] (with [FanOutPlan.base] stored as
 * `myAirBase`), copies `.worktreeinclude` files, and declines undecided `.mcp.json` servers.
 * If any step fails mid-batch, rolls back all worktrees and branches created earlier in this call before rethrowing.
 * Off EDT.
 */
fun createFanOutWorktrees(
    plan: FanOutPlan,
    onProgress: (index: Int, total: Int, spec: VariantSpec) -> Unit = { _, _, _ -> },
) {
    val included = Git.includedFiles(plan.mainRoot)
    val created = ArrayList<VariantSpec>()
    var current: VariantSpec? = null
    try {
        for ((idx, spec) in plan.specs.withIndex()) {
            onProgress(idx, plan.specs.size, spec)
            current = spec
            Git.addBranchWorktree(plan.mainRoot, spec.worktreePath, spec.branch, plan.base, startPoint = plan.baseCommit)
            copyIncluded(plan.mainRoot, spec.worktreePath, included)
            declineProjectMcpServers(spec.worktreePath)
            created += spec
            current = null
        }
    } catch (t: Throwable) {
        // Best-effort rollback of freshly created empty worktrees and branches so failed launches leave no orphans.
        // `git worktree add -b` may create the branch before failing on a non-empty target path, so also clean up `current`
        // without touching any pre-existing directory not registered as a git worktree.
        current?.let { failing ->
            runCatching {
                val registered = Git.listWorktrees(plan.mainRoot, prune = false)
                    .firstOrNull { it.path.normalize() == failing.worktreePath.normalize() }
                if (registered != null) Git.removeWorktree(plan.mainRoot, registered) { false }
            }
            runCatching {
                Git.deleteMergedBranch(plan.mainRoot, failing.branch, plan.base)
            }
        }
        for (spec in created.asReversed()) {
            runCatching {
                Git.removeWorktree(plan.mainRoot, Worktree(spec.worktreePath, spec.branch, locked = false)) { false }
            }
            runCatching {
                Git.deleteMergedBranch(plan.mainRoot, spec.branch, plan.base)
            }
        }
        throw t
    }
}
