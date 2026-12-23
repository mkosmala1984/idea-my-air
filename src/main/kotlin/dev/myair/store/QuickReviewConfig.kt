package dev.myair.store

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readText

/**
 * One background reviewer subagent used by Quick Review.
 * [prompt] holds its role instructions; null [model] or [effort] inherits from the main conductor session.
 */
data class QuickReviewer(
    val name: String,
    val description: String,
    val prompt: String,
    val model: String? = null,
    val effort: String? = null,
    val enabled: Boolean = true,
) {
    init {
        require(name.isNotBlank()) { "quick reviewer name is blank" }
        require(description.isNotBlank()) { "quick reviewer $name has a blank description" }
        require(prompt.isNotBlank()) { "quick reviewer $name has a blank prompt" }
        require(model == null || model.isNotBlank()) { "model of quick reviewer $name is blank" }
        require(effort == null || effort in EFFORTS) { "effort of quick reviewer $name is $effort, not one of $EFFORTS" }
    }
}

/**
 * Persistent settings for Quick Review (`~/.my-air/quick-review.json`).
 * [model] and [effort] configure the main conductor session; [reviewers] define its background subagents.
 */
data class QuickReviewConfig(
    val model: String? = null,
    val effort: String? = "high",
    val reviewers: List<QuickReviewer> = DEFAULT_QUICK_REVIEWERS,
    val includePrevention: Boolean = true,
    val filterNoise: Boolean = true,
) {
    init {
        require(model == null || model.isNotBlank()) { "quick review model is blank" }
        require(effort == null || effort in EFFORTS) { "quick review effort is $effort, not one of $EFFORTS" }
        require(reviewers.isNotEmpty()) { "quick review must define at least one reviewer" }
        val slugs = reviewers.map { quickReviewerSlug(it.name) }
        require(slugs.toSet().size == slugs.size) { "quick reviewer names collide: ${reviewers.map { it.name }}" }
    }
}

val DEFAULT_QUICK_REVIEWERS: List<QuickReviewer> = listOf(
    QuickReviewer(
        name = "Correctness & Completeness",
        description = "Checks whether the change achieves its goal, catches logic bugs, edge cases, and missed requirements.",
        prompt = "Review the diff for functional correctness, edge cases, logic errors, and missing requirements against the stated goal/PR context. Report only concrete findings with exact file:line and a clear failure scenario. Ignore pure formatting or style nits.",
        model = "sonnet",
        effort = "high",
    ),
    QuickReviewer(
        name = "Architecture & Security",
        description = "Checks module boundaries, API contracts, idempotency, error handling, data safety, and backward compatibility.",
        prompt = "Review the diff for architectural boundaries, contracts, backward compatibility, concurrency, idempotency, error handling, and security/data-safety risks. Report only concrete findings with exact file:line and a clear failure scenario. Skip style nits.",
        model = "opus",
        effort = "medium",
    ),
    QuickReviewer(
        name = "Tests & Regressions",
        description = "Finds critical untested paths, brittle tests, and likely regressions introduced by the change.",
        prompt = "Review the diff for missing test coverage on critical paths, fragile assertions, and likely regressions. For each finding cite the exact file:line and describe the specific regression or missing test case.",
        model = "sonnet",
        effort = "medium",
    ),
)

/** Stable lowercase agent key for Claude Code `--agents` JSON. */
fun quickReviewerSlug(name: String): String =
    name.trim().lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .ifEmpty { "reviewer" }

fun quickReviewConfigJson(config: QuickReviewConfig): String =
    GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(config)

fun parseQuickReviewConfig(text: String, source: Path = Path.of("quick-review.json")): QuickReviewConfig {
    val root = Keys(
        JsonParser.parseString(text),
        "quick review config",
        source,
        required = emptySet(),
        optional = setOf("model", "effort", "reviewers", "includePrevention", "filterNoise"),
    )
    val model = if (root.has("model")) root.string("model") else null
    val effort = if (root.has("effort")) root.string("effort") else "high"
    val includePrevention = if (root.has("includePrevention")) root.boolean("includePrevention") else true
    val filterNoise = if (root.has("filterNoise")) root.boolean("filterNoise") else true
    val reviewers = if (root.has("reviewers")) {
        root.array("reviewers").map { el ->
            Keys(
                el,
                "quick reviewer",
                source,
                required = setOf("name", "description", "prompt"),
                optional = setOf("model", "effort", "enabled"),
            ).run {
                QuickReviewer(
                    name = string("name"),
                    description = string("description"),
                    prompt = string("prompt"),
                    model = if (has("model")) string("model") else null,
                    effort = if (has("effort")) string("effort") else null,
                    enabled = if (has("enabled")) boolean("enabled") else true,
                )
            }
        }
    } else {
        DEFAULT_QUICK_REVIEWERS
    }
    return QuickReviewConfig(
        model = model,
        effort = effort,
        reviewers = reviewers,
        includePrevention = includePrevention,
        filterNoise = filterNoise,
    )
}

/** `~/.my-air/quick-review.json`, cached by modification time and size; missing file returns defaults. */
class QuickReviewConfigStore(val file: Path) {
    private var cached: Pair<Pair<FileTime, Long>, Result<QuickReviewConfig>>? = null

    @Synchronized
    fun read(): Result<QuickReviewConfig> {
        if (!file.exists()) return Result.success(QuickReviewConfig())
        val stamp = file.getLastModifiedTime() to file.fileSize()
        cached?.takeIf { it.first == stamp }?.let { return it.second }
        return runCatching { parseQuickReviewConfig(file.readText(), file) }.also { cached = stamp to it }
    }

    @Synchronized
    fun write(config: QuickReviewConfig) {
        file.parent.createDirectories()
        writeAtomically(file, quickReviewConfigJson(config))
        cached = null
    }

    companion object {
        val INSTANCE = QuickReviewConfigStore(Homes.myAir.resolve("quick-review.json"))
    }
}
