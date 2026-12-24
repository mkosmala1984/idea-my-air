package dev.myair.store

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.useLines

const val MODE_FLAG = "--permission-mode"
private const val BYPASS_FLAG = "--dangerously-skip-permissions"
private val SETTING_FLAGS = listOf("--model", "--effort", MODE_FLAG)

/** The permission modes as [MODE_FLAG] names them, from the one that lets claude do least. */
private val MODES_BY_FREEDOM = listOf("plan", "dontAsk", "manual", "acceptEdits", "auto", "bypassPermissions")

/** The name [MODE_FLAG] has for a mode; the stream and the transcript call `manual` by its older name. */
fun modeFlagValue(mode: String): String = if (mode == "default") "manual" else mode

/**
 * The model, effort and permission mode of a session as [flags] of `claude` with their values, for its next process.
 * [terminal]: a terminal ran the session last, and what the user changed there My Air was not told.
 */
data class SessionSettings(val flags: Map<String, String>, val terminal: Boolean)

/** The settings among [flags], and the other flags in their order. */
fun splitSettings(flags: List<String>): Pair<Map<String, String>, List<String>> {
    val settings = LinkedHashMap<String, String>()
    val rest = ArrayList<String>()
    var i = 0
    while (i < flags.size) {
        val flag = flags[i++]
        when (flag) {
            in SETTING_FLAGS -> {
                require(i < flags.size) { "$flag without a value in $flags" }
                settings[flag] = flags[i++]
            }
            // Left as it is, it would win over a stricter mode.
            BYPASS_FLAG -> settings[MODE_FLAG] = "bypassPermissions"
            else -> rest += flag
        }
    }
    return settings to rest
}

/**
 * What the next process of a session runs with: [tab], the settings its tab was opened with, then what was [kept] of the
 * session, never with a freer mode than the user chose last. [launched]: a process of the tab ran before, so [kept] is newer
 * than [tab]. [transcriptMode]: the mode the transcript tells last, which counts after a terminal.
 */
fun nextSettings(tab: Map<String, String>, launched: Boolean, kept: SessionSettings?, transcriptMode: String?): Map<String, String> {
    val asked = tab[MODE_FLAG]
    val chosen = kept?.flags?.get(MODE_FLAG)
    var mode = if (asked == null || chosen == null || launched) chosen ?: asked else stricter(chosen, asked)
    if (transcriptMode != null && kept?.terminal != false) {
        val last = modeFlagValue(transcriptMode)
        // A script may have run the session in a freer mode than the user's default: only a strict one counts by itself.
        mode = if (mode != null) stricter(mode, last) else last.takeIf { freedom(it) < freedom("auto") }
    }
    return tab + kept?.flags.orEmpty() + listOfNotNull(mode?.let { MODE_FLAG to it })
}

private fun stricter(a: String, b: String) = if (freedom(a) <= freedom(b)) a else b

private fun freedom(mode: String) = MODES_BY_FREEDOM.indexOf(mode).also { require(it >= 0) { "unknown permission mode '$mode', expected one of $MODES_BY_FREEDOM" } }

/** The permission mode [transcript] tells last, in claude's words; null when it tells none. */
fun lastMode(transcript: Path): String? = transcript.useLines { lines ->
    lines.filter { "\"permissionMode\":" in it }.mapNotNull { line ->
        // The last line may be half written.
        val root = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@mapNotNull null
        root["permissionMode"]?.takeIf { root["isSidechain"]?.asBoolean != true }?.asString
    }.lastOrNull()
}

/** `<dir>/<session>.json`: the [SessionSettings] of every session the session view ran. Not for the EDT, but for [carryOver]. */
class SessionSettingsStore(private val dir: Path) {
    fun read(session: String): SessionSettings? {
        val file = file(session)
        if (!file.exists()) return null
        val root = JsonParser.parseString(file.readText()).asJsonObject
        check(root["version"].asInt == VERSION) { "$file has version ${root["version"]}, this My Air knows $VERSION" }
        val flags = root.getAsJsonObject("flags").entrySet().associate { (flag, value) -> flag to value.asString }
        check(flags.keys.all { it in SETTING_FLAGS }) { "$file has flags other than $SETTING_FLAGS: ${flags.keys}" }
        flags[MODE_FLAG]?.let(::freedom)
        return SessionSettings(flags, root["terminal"].asBoolean)
    }

    fun write(session: String, settings: SessionSettings) {
        dir.createDirectories()
        val root = JsonObject().apply {
            addProperty("version", VERSION)
            add("flags", JsonObject().apply { settings.flags.forEach(::addProperty) })
            addProperty("terminal", settings.terminal)
        }
        writeAtomically(file(session), root.toString())
    }

    /** The process that ran [from] shows [to] now (`/clear`, `/resume`), still with its settings; what is known of [to] stays. */
    fun carryOver(from: String, to: String) {
        val settings = read(from) ?: return
        if (read(to) == null) write(to, settings)
    }

    private fun file(session: String): Path {
        require(session.matches(Regex("[A-Za-z0-9-]+"))) { "no session id: $session" }
        return dir.resolve("$session.json")
    }

    companion object {
        private const val VERSION = 1
        private val shared by lazy { SessionSettingsStore(Homes.myAir.resolve("session-settings")) }

        fun getInstance() = shared
    }
}
