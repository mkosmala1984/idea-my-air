package dev.myair.store

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSession
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

/** The levels `claude --effort` takes. */
val EFFORTS = listOf("low", "medium", "high", "xhigh", "max")

/** A model and effort a configuration with several of them offers at the click; a null part leaves its flag out. */
data class Variant(val model: String? = null, val effort: String? = null) {
    init {
        require(model != null || effort != null) { "a model and effort pair sets neither" }
        require(model?.isBlank() != true) { "a model and effort pair has a blank model" }
        require(effort == null || effort in EFFORTS) { "effort of a pair is $effort, not one of $EFFORTS" }
    }
}

/**
 * A way to start a new session. A null [model] or [effort] leaves its flag out, so `claude` takes its own setting; a
 * null [project] is the directory of the IDE project. [worktree]: start in a new worktree off [base], or off a branch
 * picked at start when [base] is null. [addDirs] go to `--add-dir`. [pinned] gives the preset its own toolbar button.
 * [prompt] is the first message of its sessions; [askMore] opens the composer with it typed in, to add to it before the start.
 * [variants], none or at least two, are the model and effort pairs picked from at the click, in place of [model] and [effort].
 * [profile] names the Claude Code profile its sessions run in; null is `default`.
 */
data class Preset(
    val name: String,
    val model: String? = null,
    val effort: String? = null,
    val project: String? = null,
    val worktree: Boolean = false,
    val base: String? = null,
    val addDirs: List<String> = emptyList(),
    val pinned: Boolean = false,
    val prompt: String? = null,
    val askMore: Boolean = false,
    val variants: List<Variant> = emptyList(),
    val profile: String? = null,
    val disabledMcpServers: List<String> = emptyList(),
) {
    init {
        require(name.isNotBlank()) { "preset name is blank" }
        require(listOfNotNull(model, project, base, prompt, profile).plus(addDirs).none { it.isBlank() }) { "preset $name has a blank value" }
        require(disabledMcpServers.none { it.isBlank() || it.any(Char::isWhitespace) }) { "preset $name has a blank or whitespace MCP server name" }
        require(disabledMcpServers.toSet().size == disabledMcpServers.size) { "preset $name repeats a disabled MCP server" }
        require(effort == null || effort in EFFORTS) { "effort of preset $name is $effort, not one of $EFFORTS" }
        require(worktree || base == null) { "preset $name has a base branch without a worktree" }
        require(variants.size != 1) { "preset $name has a single model and effort pair; set its model and effort instead" }
        require(variants.toSet().size == variants.size) { "preset $name repeats a model and effort pair" }
        require(variants.isEmpty() || model == null && effort == null) { "preset $name has both a model or effort and pairs" }
    }

    /** This preset with [variant]'s model and effort and no pairs left to pick from. */
    fun withVariant(variant: Variant): Preset {
        require(variant in variants) { "$variant is not a pair of preset $name" }
        return copy(model = variant.model, effort = variant.effort, variants = emptyList())
    }

    /** This preset where no pair is picked: with its first pair, or as it is without pairs. */
    fun firstVariant(): Preset = variants.firstOrNull()?.let(::withVariant) ?: this

    /** [prompt]'s first line for a tooltip, cut to 40 characters with an ellipsis. */
    fun promptHead(): String? = prompt?.lineSequence()?.first()?.let { if (it.length > 40) it.take(40) + "…" else it }

    /** The directory its sessions start in: [project], else [ideBase], the IDE project's. */
    fun dir(ideBase: Path): Path = project?.let(Path::of) ?: ideBase

    /** Of [dir], where a session starts, and [addDirs], those that are not directories. */
    fun missingDirs(dir: Path): List<Path> = (listOf(dir) + addDirs.map(Path::of)).filterNot { it.isDirectory() }

    /**
     * The `claude` arguments it adds to `--session-id`, ending with [prompt], the session's first message. It follows
     * `--`: `--add-dir` takes every argument after it, and a prompt naming a subcommand (`mcp`) would run that instead.
     */
    fun claudeArgs(prompt: String? = null): List<String> = buildList {
        model?.let { addAll(listOf("--model", it)) }
        effort?.let { addAll(listOf("--effort", it)) }
        addDirs.forEach { addAll(listOf("--add-dir", it)) }
        prompt?.let {
            require(it.isNotBlank()) { "blank first prompt" }
            addAll(listOf("--", it))
        }
    }
}

/**
 * A preset that starts sessions as [session] runs: its model, effort, project and added directories, and a worktree when it
 * runs in one. The transcript does not name the worktree's base, so that is picked at start.
 */
fun presetOf(session: ClaudeSession, name: String) = Preset(
    name, session.model, session.effort, session.project.toString(), worktree = session.cwd != session.project,
    addDirs = session.addedDirs.map { it.toString() }, profile = session.profile.takeIf { it != DEFAULT_PROFILE },
)

/**
 * The first message of a session that continues [session]: its id, its title on one line and where its transcript lies,
 * so the new session can read how the previous one ended.
 */
fun continuationPrompt(session: ClaudeSession) =
    "This session continues Claude Code session ${session.id} (${session.title.replace(Regex("\\s+"), " ").trim()}). " +
        "Its transcript is ${checkNotNull(session.transcript) { "session ${session.id} has no transcript" }}. Read its end, sum up in a few lines where that session " +
        "stopped and what was left to do, then wait for my instructions."

fun checkPresets(presets: List<Preset>) {
    val names = presets.map { it.name }
    check(names.toSet().size == names.size) { "preset names repeat: $names" }
}

fun presetsJson(presets: List<Preset>): String {
    checkPresets(presets)
    val gson = GsonBuilder().setPrettyPrinting().create()
    val tree = gson.toJsonTree(mapOf("presets" to presets))
    // Without pairs or disabled MCP servers the keys are left out, so a build before them still reads the file.
    val entries = tree.asJsonObject["presets"].asJsonArray.map { it.asJsonObject }
    entries.filter { it["variants"].asJsonArray.isEmpty }.forEach { it.remove("variants") }
    entries.filter { it["disabledMcpServers"].asJsonArray.isEmpty }.forEach { it.remove("disabledMcpServers") }
    return gson.toJson(tree)
}

fun parsePresets(text: String): List<Preset> {
    val root = JsonParser.parseString(text).asJsonObject
    check(root.keySet() == setOf("presets")) { "unexpected keys in presets: ${root.keySet()}" }
    return root["presets"].asJsonArray.map { element ->
        val preset = element.asJsonObject
        check(PRESET_KEYS.containsAll(preset.keySet())) { "unexpected keys in a preset: ${preset.keySet()}" }
        Preset(
            preset.string("name")!!,
            preset.string("model"),
            preset.string("effort"),
            preset.string("project"),
            preset.boolean("worktree"),
            preset.string("base"),
            preset["addDirs"]?.asJsonArray?.map { it.string() }.orEmpty(),
            preset.boolean("pinned"),
            preset.string("prompt"),
            preset.boolean("askMore"),
            preset["variants"]?.asJsonArray?.map { it.variant() }.orEmpty(),
            preset.string("profile"),
            preset["disabledMcpServers"]?.asJsonArray?.map { it.string() }.orEmpty(),
        )
    }.also(::checkPresets)
}

private val PRESET_KEYS = setOf("name", "model", "effort", "project", "worktree", "base", "addDirs", "pinned", "prompt", "askMore", "variants", "profile", "disabledMcpServers")

private fun JsonElement.variant(): Variant {
    val pair = asJsonObject
    check(setOf("model", "effort").containsAll(pair.keySet())) { "unexpected keys in a model and effort pair: ${pair.keySet()}" }
    return Variant(pair.string("model"), pair.string("effort"))
}

/**
 * The pairs typed in the configuration dialog, one per non-blank line: a word among [EFFORTS] is the effort, any other the
 * model, `-` nothing (`- low`).
 */
fun parseVariants(text: String): List<Variant> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
    val words = line.split(Regex("\\s+")).filter { it != "-" }
    val (efforts, models) = words.partition { it in EFFORTS }
    require(efforts.size <= 1 && models.size <= 1 && words.isNotEmpty()) { "not a model and effort pair: $line" }
    Variant(models.singleOrNull(), efforts.singleOrNull())
}

/** [variants] as [parseVariants] reads them. */
fun variantsText(variants: List<Variant>) = variants.joinToString("\n") { "${it.model ?: "-"} ${it.effort ?: ""}".trim() }

private fun JsonObject.string(key: String) = get(key)?.string()

private fun JsonObject.boolean(key: String) = get(key)?.let {
    check(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "$key in a preset is not a boolean: $it" }
    it.asBoolean
} ?: false

private fun JsonElement.string(): String {
    check(isJsonPrimitive && asJsonPrimitive.isString) { "value in a preset is not a string: $this" }
    return asString
}

/**
 * `~/.my-air/presets.json`, shared by every IDE. The toolbar reads it on every update, so it is parsed again only when
 * the file's time or size changes.
 */
class PresetStore(val file: Path) {
    private var cached: Pair<Pair<FileTime, Long>, Result<List<Preset>>>? = null

    /** A failure carries what is wrong with the file. */
    @Synchronized
    fun read(): Result<List<Preset>> {
        if (!file.exists()) return Result.success(emptyList())
        val stamp = file.getLastModifiedTime() to file.fileSize()
        cached?.takeIf { it.first == stamp }?.let { return it.second }
        return runCatching { parsePresets(file.readText()) }.also { cached = stamp to it }
    }

    fun write(presets: List<Preset>) {
        file.parent.createDirectories()
        writeAtomically(file, presetsJson(presets))
    }

    companion object {
        val INSTANCE = PresetStore(Homes.myAir.resolve("presets.json"))
    }
}
