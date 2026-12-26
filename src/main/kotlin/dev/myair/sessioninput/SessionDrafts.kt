package dev.myair.sessioninput

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.sessionview.ImageAttachment
import dev.myair.sessionview.UserMessage
import dev.myair.store.writeAtomically
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText

class DraftImage(val name: String, val image: ImageAttachment)

/** A message not sent yet. */
class Draft(val text: String, val images: List<DraftImage>) {
    val isEmpty get() = text.isBlank() && images.isEmpty()
}

/**
 * The unsent messages of sessions, `<dir>/<session>/draft.json` with the images beside it, each written once, as the text
 * is written again after every pause in typing. For background threads.
 */
class SessionDrafts(private val dir: Path) {
    fun read(session: String): Draft? {
        val folder = folder(session)
        val file = folder.resolve(FILE)
        if (!file.exists()) return null
        val root = JsonParser.parseString(file.readText()).asJsonObject
        return Draft(root["text"].asString, root["images"].asJsonArray.map { it.asJsonObject }.map {
            DraftImage(it["name"].asString, ImageAttachment(it["type"].asString, folder.resolve(it["file"].asString).readBytes()))
        })
    }

    /** Keeps [draft] in place of the one before; an empty one leaves nothing behind. */
    fun write(session: String, draft: Draft) {
        val folder = folder(session)
        if (draft.isEmpty) return delete(folder)
        folder.createDirectories()
        val images = JsonArray()
        val files = draft.images.mapTo(HashSet()) { image ->
            val name = sha256(image.image.bytes)
            val file = folder.resolve(name)
            if (!file.exists()) {
                val temp = folder.resolve("$name.tmp")
                Files.write(temp, image.image.bytes)
                Files.move(temp, file)
            }
            images.add(JsonObject().apply { addProperty("name", image.name); addProperty("type", image.image.mediaType); addProperty("file", name) })
            name
        }
        writeAtomically(folder.resolve(FILE), Gson().toJson(JsonObject().apply { addProperty("text", draft.text); add("images", images) }))
        folder.listDirectoryEntries().filter { it.name != FILE && it.name !in files }.forEach { it.deleteIfExists() }
    }

    /** Puts [messages], which nobody read, in front of the draft of [session]. */
    fun putBack(session: String, messages: List<UserMessage>) = write(session, returned(messages, read(session)))

    private fun delete(folder: Path) {
        if (!folder.exists()) return
        // First, so what a crash leaves behind is no draft.
        folder.resolve(FILE).deleteIfExists()
        folder.listDirectoryEntries().forEach { it.deleteIfExists() }
        folder.deleteIfExists()
    }

    private fun folder(session: String): Path {
        require(session.matches(Regex("[A-Za-z0-9-]+"))) { "no session id: $session" }
        return dir.resolve(session)
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val FILE = "draft.json"
    }
}

/** What claude had not read when it ended, in front of [draft]. */
fun returned(messages: List<UserMessage>, draft: Draft?) = Draft(
    (messages.map { it.text } + draft?.text.orEmpty()).filter { it.isNotBlank() }.joinToString("\n"),
    messages.flatMap { it.images }.map { DraftImage("Image", it) } + draft?.images.orEmpty(),
)
