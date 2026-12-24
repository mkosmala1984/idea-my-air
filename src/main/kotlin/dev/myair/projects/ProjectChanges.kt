package dev.myair.projects

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectNote
import dev.myair.store.ThreadStartMode

/** One change of `my_air_project_apply`. */
sealed interface ProjectChange {
    data class Settings(val edit: (ClaudeProject) -> ClaudeProject) : ProjectChange
    data class Remember(val note: ProjectNote) : ProjectChange
    data class Forget(val name: String) : ProjectChange
    data class StopThread(val task: String) : ProjectChange
}

/** Reads the JSON array of changes; an unknown op, field or value throws naming the 1-based change, before anything is applied. */
object ProjectChanges {
    private val SETTINGS = setOf("start", "maxThreads", "base", "model", "effort", "permissionMode", "addDirs", "disabledMcpServers")

    fun parse(changes: String): List<ProjectChange> {
        val array = try {
            JsonParser.parseString(changes)
        } catch (e: JsonParseException) {
            throw IllegalArgumentException("changes is not JSON: ${e.message}", e)
        }
        require(array.isJsonArray && array.asJsonArray.size() > 0) { "changes must be a JSON array with at least one change" }
        return array.asJsonArray.mapIndexed { i, el ->
            try {
                require(el.isJsonObject) { "not an object: $el" }
                change(el.asJsonObject)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("change ${i + 1}: ${e.message}", e)
            }
        }
    }

    private fun change(o: JsonObject): ProjectChange = when (val op = o.string("op")) {
        "set_settings" -> {
            require(o.size() > 1) { "no setting given" }
            ProjectChange.Settings(settings(o))
        }
        "pause", "resume" -> {
            o.fields(emptySet())
            ProjectChange.Settings { it.copy(paused = op == "pause") }
        }
        "remember" -> {
            o.fields(setOf("name", "description", "body"))
            ProjectChange.Remember(ProjectNote(o.string("name"), o.string("description"), o.string("body").trim()))
        }
        "forget" -> {
            o.fields(setOf("name"))
            ProjectChange.Forget(o.string("name"))
        }
        "stop_thread" -> {
            o.fields(setOf("task"))
            ProjectChange.StopThread(o.string("task"))
        }
        else -> throw IllegalArgumentException("unknown op '$op', expected set_settings, remember, forget, pause, resume or stop_thread")
    }

    /** The settings of a new project: those of the JSON object [settings] over the defaults. */
    fun newProject(settings: String): ClaudeProject {
        val given = try {
            JsonParser.parseString(settings)
        } catch (e: JsonParseException) {
            throw IllegalArgumentException("settings is not JSON: ${e.message}", e)
        }
        require(given.isJsonObject) { "settings must be a JSON object" }
        require(!given.asJsonObject.has("op")) { "unknown field(s) [op]" }
        return settings(given.asJsonObject)(ClaudeProject())
    }

    private fun settings(o: JsonObject): (ClaudeProject) -> ClaudeProject {
        o.fields(SETTINGS)
        // Read now, so a wrong value is refused before anything is applied.
        val edits = buildList<(ClaudeProject) -> ClaudeProject> {
            if (o.has("start")) ThreadStartMode.of(o.string("start")).let { v -> add { it.copy(start = v) } }
            if (o.has("maxThreads")) o.int("maxThreads").let { v -> add { it.copy(maxThreads = v) } }
            if (o.has("base")) o.nullable("base").let { v -> add { it.copy(base = v) } }
            if (o.has("model")) o.nullable("model").let { v -> add { it.copy(model = v) } }
            if (o.has("effort")) o.nullable("effort").let { v -> add { it.copy(effort = v) } }
            if (o.has("permissionMode")) o.string("permissionMode").let { v -> add { it.copy(permissionMode = v) } }
            if (o.has("addDirs")) o.strings("addDirs").let { v -> add { it.copy(addDirs = v) } }
            if (o.has("disabledMcpServers")) o.strings("disabledMcpServers").let { v -> add { it.copy(disabledMcpServers = v) } }
        }
        val edit = { project: ClaudeProject -> edits.fold(project) { p, e -> e(p) } }
        edit(ClaudeProject())
        return edit
    }

    private fun JsonObject.fields(allowed: Set<String>) {
        val unknown = keySet() - allowed - "op"
        require(unknown.isEmpty()) { "unknown field(s) ${unknown.sorted()}" }
    }

    private fun JsonObject.string(key: String): String {
        val el = requireNotNull(get(key)) { "missing '$key'" }
        require(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "'$key' must be a string" }
        return el.asString
    }

    private fun JsonObject.nullable(key: String): String? = if (get(key).isJsonNull) null else string(key)

    private fun JsonObject.int(key: String): Int {
        val number = requireNotNull(get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()) { "'$key' must be a whole number" }
        return number
    }

    private fun JsonObject.strings(key: String): List<String> {
        val el = get(key)
        require(el.isJsonArray && el.asJsonArray.all { it.isJsonPrimitive && it.asJsonPrimitive.isString }) { "'$key' must be an array of strings" }
        return el.asJsonArray.map { it.asString }
    }
}
