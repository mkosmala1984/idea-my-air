package dev.myair.sessionpage

import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl
import com.intellij.openapi.project.Project
import com.intellij.testFramework.BinaryLightVirtualFile
import dev.myair.sessionview.OpenedImage
import dev.myair.sessionview.Prompt
import dev.myair.sessionview.SessionImage
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.Turn
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * An image of a message or of a tool's result, for the IDE's image viewer. It is in memory only: nothing is written, and after its tab
 * is closed only the IDE's Reopen Closed Tab has it, up to the limit of tabs. Two of the same [image] are equal, so opening it again
 * shows the tab it has.
 */
class SessionImageFile(name: String, private val image: SessionImage, opened: OpenedImage) :
    // Back and Forward keep the files of the places they go to, pixels too, long after their tabs are closed.
    BinaryLightVirtualFile(name, opened.bytes), EditorHistoryManager.OptionallyIncluded, IdeDocumentHistoryImpl.SkipFromDocumentHistory {
    init {
        isWritable = false
    }

    // It could not be opened again after a restart.
    override fun isIncludedInEditorHistory(project: Project) = false
    override fun isPersistedInEditorHistory() = false

    override fun equals(other: Any?) = other is SessionImageFile && other.image == image
    override fun hashCode() = image.hashCode()
}

private val SENT = DateTimeFormatter.ofPattern("d MMM HH.mm", Locale.ENGLISH)

/** The name of image [index] of [prompt] in a tab: which one it is, and the time the thread shows at its message. */
fun imageName(prompt: Prompt, index: Int, extension: String, zone: ZoneId = ZoneId.systemDefault()): String {
    val number = prompt.images[index].number
    val which = if (number != null) "Image #$number" else if (prompt.images.size > 1) "Image ${index + 1} of ${prompt.images.size}" else "Image"
    return "$which, ${SENT.withZone(zone).format(prompt.time)}.$extension"
}

private const val MAX_SOURCE = 60

/**
 * The name of image [index] of the result of [tool] in a tab: its number among those of [turn]'s tools, the file it was read
 * from or the tool that gave it, and the time the turn began.
 */
fun imageName(turn: Turn, tool: ToolItem, index: Int, extension: String, zone: ZoneId = ZoneId.systemDefault()): String {
    val number = turn.items.takeWhile { it !== tool }.sumOf { (it as? ToolItem)?.images?.size ?: 0 } + index + 1
    val file = tool.input["file_path"]?.takeIf { it.isJsonPrimitive }?.asString?.substringAfterLast('/')?.substringAfterLast('\\')?.substringBeforeLast('.')
    // Claude wrote both, so only what a file's name may hold is taken.
    val source = (file ?: tool.name.substringAfterLast("__")).replace(Regex("""[^\p{L}\p{N} ._()-]"""), "").take(MAX_SOURCE)
    return "Image $number, $source, ${SENT.withZone(zone).format(turn.started)}.$extension"
}
