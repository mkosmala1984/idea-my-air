package dev.myair.remarks

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.store.withFileLock
import dev.myair.store.writeAtomically
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText

/** `<dir>/<session>.json`: the remarks of a session not written into a message yet; no file when there are none. Not for the EDT. */
class RemarkStore(private val dir: Path) {
    fun read(session: String): List<Remark> {
        val file = file(session)
        if (!file.exists()) return emptyList()
        val root = JsonParser.parseString(file.readText()).asJsonObject
        check(root["version"].asInt == VERSION) { "$file has version ${root["version"]}, this My Air knows $VERSION" }
        return root["remarks"].asJsonArray.map { remarkOf(it.asJsonObject) }
    }

    /** Replaces the remarks of [session] by what [change] makes of them and returns that. */
    fun change(session: String, change: (List<Remark>) -> List<Remark>): List<Remark> {
        dir.createDirectories()
        val file = file(session)
        return withFileLock(file) {
            change(read(session)).also { remarks ->
                if (remarks.isEmpty()) file.deleteIfExists()
                else writeAtomically(file, JsonObject().apply {
                    addProperty("version", VERSION)
                    add("remarks", JsonArray().apply { remarks.forEach { add(jsonOf(it)) } })
                }.toString())
            }
        }
    }

    private fun jsonOf(remark: Remark) = JsonObject().apply {
        addProperty("id", remark.id)
        addProperty("turn", remark.turn)
        addProperty("path", remark.path)
        addProperty("shown", remark.shown)
        addProperty("side", remark.side.wire)
        addProperty("first", remark.first)
        addProperty("last", remark.last)
        addProperty("whole", remark.whole)
        addProperty("removed", remark.removed)
        addProperty("quote", remark.quote)
        remark.sum?.let { addProperty("sum", it) }
        addProperty("text", remark.text)
    }

    private fun remarkOf(json: JsonObject): Remark {
        fun field(name: String): JsonElement = checkNotNull(json[name]) { "a remark without $name" }
        val side = field("side").asString
        return Remark(
            field("id").asString, field("turn").asString, field("path").asString, field("shown").asString,
            checkNotNull(RemarkSide.entries.firstOrNull { it.wire == side }) { "unknown side of a remark: $side" },
            field("first").asInt, field("last").asInt, field("whole").asBoolean, field("removed").asBoolean, field("quote").asString, json["sum"]?.asString, field("text").asString,
        )
    }

    private fun file(session: String): Path {
        require(session.matches(Regex("[A-Za-z0-9-]+"))) { "no session id: $session" }
        return dir.resolve("$session.json")
    }

    private companion object {
        const val VERSION = 1
    }
}
