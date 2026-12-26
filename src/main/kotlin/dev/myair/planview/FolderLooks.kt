package dev.myair.planview

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.editor.SessionLook
import dev.myair.store.Homes
import dev.myair.store.withFileLock
import dev.myair.store.writeAtomically
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * What a folder's tab starts its manager as: as it was [kept] for the folder, else as the user chose for sessions
 * ([chosen]) when this is the manager's [first] start; one started before looks were kept stays in its terminal.
 */
fun managerLook(kept: SessionLook?, first: Boolean, chosen: SessionLook): SessionLook = kept ?: if (first) chosen else SessionLook.TERMINAL

/**
 * `~/.my-air/folder-looks.json`: what the tab of each folder shows its manager as, by folder id, shared by every IDE. A
 * file of its own, since the stores that name the managers throw at keys they do not know, in older installs too. The entry
 * of a folder gone stays: a history restore brings the folder back.
 */
class FolderLookStore(private val file: Path) {
    fun read(): Map<String, SessionLook> = if (!file.exists()) emptyMap() else
        JsonParser.parseString(file.readText()).asJsonObject.entrySet().associate { (folder, look) -> folder to parsed(look.asString) }

    @Synchronized
    fun keep(folderId: String, look: SessionLook) {
        file.parent.createDirectories()
        withFileLock(file) {
            val before = read()
            if (before[folderId] != look) writeAtomically(file, GSON.toJson((before + (folderId to look)).mapValues { written(it.value) }))
        }
    }

    /** Keeps the look of [file] when it is a folder's manager. */
    fun keepOf(file: ClaudeSessionVirtualFile) {
        (tabFileOf(file) as? FolderTabFile)?.let { keep(it.folderId, file.look) }
    }

    private fun written(look: SessionLook) = look.name.lowercase(Locale.ROOT)

    private fun parsed(name: String) = checkNotNull(SessionLook.entries.firstOrNull { written(it) == name }) { "unknown look '$name' in $file" }

    companion object {
        private val GSON = GsonBuilder().setPrettyPrinting().create()
        private val shared by lazy { FolderLookStore(Homes.myAir.resolve("folder-looks.json")) }

        fun getInstance() = shared
    }
}
