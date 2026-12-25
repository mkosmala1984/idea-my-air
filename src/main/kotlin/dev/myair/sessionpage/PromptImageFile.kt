package dev.myair.sessionpage

import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.project.Project
import com.intellij.testFramework.BinaryLightVirtualFile
import dev.myair.sessionview.OpenedImage
import dev.myair.sessionview.Prompt
import dev.myair.sessionview.PromptImage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * An image of a message, for the IDE's image viewer. It is in memory only: nothing is written, and closing its tab lets go
 * of it. Two of the same [image] are equal, so opening it again shows the tab it has.
 */
class PromptImageFile(name: String, private val image: PromptImage, opened: OpenedImage) :
    BinaryLightVirtualFile(name, opened.bytes), EditorHistoryManager.OptionallyIncluded {
    init {
        isWritable = false
    }

    // It could not be opened again after a restart.
    override fun isIncludedInEditorHistory(project: Project) = false
    override fun isPersistedInEditorHistory() = false

    override fun equals(other: Any?) = other is PromptImageFile && other.image == image
    override fun hashCode() = image.hashCode()
}

private val SENT = DateTimeFormatter.ofPattern("d MMM HH.mm", Locale.ENGLISH)

/** The name of image [index] of [prompt] in a tab: which one it is, and the time the thread shows at its message. */
fun imageName(prompt: Prompt, index: Int, extension: String, zone: ZoneId = ZoneId.systemDefault()): String {
    val number = prompt.images[index].number
    val which = if (number != null) "Image #$number" else if (prompt.images.size > 1) "Image ${index + 1} of ${prompt.images.size}" else "Image"
    return "$which, ${SENT.withZone(zone).format(prompt.time)}.$extension"
}
