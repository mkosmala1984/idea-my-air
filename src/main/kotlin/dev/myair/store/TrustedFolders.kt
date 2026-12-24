package dev.myair.store

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.TrustScope
import dev.myair.claude.trustedByClaude
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.readText

/**
 * `~/.my-air/trusted-folders.json`: the folders the user trusted when My Air asked, per profile. `claude` keeps its own record
 * in `.claude.json`, which every running one rewrites, so My Air only reads that one. [home]: `claude` never records
 * the trust of the home folder, and neither does this.
 */
class TrustedFolders(private val file: Path, private val home: Path, private val defaultClaudeJson: Path) {
    /** Whether a session of [profile] may start in [scope] without asking. */
    fun isTrusted(profile: Profile, scope: TrustScope): Boolean {
        val claudeJson = if (profile.isDefault) defaultClaudeJson else profile.dir.resolve(".claude.json")
        val own = read()[profile.name].orEmpty()
        return scope.accepted.any { it.invariantSeparatorsPathString in own } || trustedByClaude(claudeJson, scope)
    }

    /** Records the user's yes, unless it is for the home folder and so counts only for the session it was given to. */
    fun trust(profile: Profile, scope: TrustScope) {
        if (scope.folder == home) return
        file.parent.createDirectories()
        withFileLock(file) {
            val all = read()
            write(all + (profile.name to (all[profile.name].orEmpty() + scope.folder.invariantSeparatorsPathString)))
        }
    }

    private fun read(): Map<String, Set<String>> {
        if (!file.exists()) return emptyMap()
        val root = JsonParser.parseString(file.readText()).asJsonObject
        check(root["version"].asInt == VERSION) { "$file has version ${root["version"]}, this My Air knows $VERSION" }
        return root.getAsJsonObject("profiles").entrySet().associate { (name, folders) -> name to folders.asJsonArray.mapTo(LinkedHashSet()) { it.asString } }
    }

    private fun write(folders: Map<String, Set<String>>) {
        val profiles = JsonObject()
        for ((name, paths) in folders) profiles.add(name, JsonArray().apply { paths.forEach(::add) })
        val root = JsonObject().apply { addProperty("version", VERSION); add("profiles", profiles) }
        writeAtomically(file, GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root))
    }

    companion object {
        private const val VERSION = 1
        private val shared by lazy {
            val home = Path.of(System.getProperty("user.home"))
            TrustedFolders(Homes.myAir.resolve("trusted-folders.json"), home.toRealPath(), home.resolve(".claude.json"))
        }

        fun getInstance() = shared
    }
}
