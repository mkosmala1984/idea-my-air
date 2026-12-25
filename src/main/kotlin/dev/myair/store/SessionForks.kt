package dev.myair.store

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * Where a session began that another one's conversation was copied into: [source]'s, up to its transcript's line [upTo].
 * [ownPrompt]: the source works under a system prompt that is not this session's. claude copies the recorded one along
 * with the conversation, so every process of the session has to be told not to take it.
 */
data class ForkOrigin(val source: String, val upTo: String, val title: String, val ownPrompt: Boolean)

/**
 * `<dir>/<session>.json`: the [ForkOrigin] of every session begun from a point of another. claude writes the new transcript
 * only with the first message, so until then nothing else tells what the session begins with. Not for the EDT.
 */
class SessionForkStore(private val dir: Path) {
    fun read(session: String): ForkOrigin? {
        val file = file(session)
        if (!file.exists()) return null
        val root = JsonParser.parseString(file.readText()).asJsonObject
        check(root["version"].asInt == VERSION) { "$file has version ${root["version"]}, this My Air knows $VERSION" }
        return ForkOrigin(root["source"].asString, root["upTo"].asString, root["title"].asString, root["ownPrompt"].asBoolean)
    }

    fun write(session: String, origin: ForkOrigin) {
        dir.createDirectories()
        writeAtomically(file(session), JsonObject().apply {
            addProperty("version", VERSION)
            addProperty("source", origin.source)
            addProperty("upTo", origin.upTo)
            addProperty("title", origin.title)
            addProperty("ownPrompt", origin.ownPrompt)
        }.toString())
    }

    private fun file(session: String): Path {
        require(session.matches(Regex("[A-Za-z0-9-]+"))) { "no session id: $session" }
        return dir.resolve("$session.json")
    }

    companion object {
        private const val VERSION = 1
        private val shared by lazy { SessionForkStore(Homes.myAir.resolve("forks")) }

        fun getInstance() = shared
    }
}
