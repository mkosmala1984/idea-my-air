package dev.myair.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.ArchiveFileSystem
import dev.myair.editor.fileReference
import dev.myair.editor.putIntoSession
import dev.myair.editor.selectedLines

private const val TEXT = "Add to Claude Session"

/** Why claude could not read [file] as the editor shows it; null when it can. */
private fun unreadable(file: VirtualFile): String? = when {
    file.fileSystem is ArchiveFileSystem -> "the file is inside an archive"
    !file.isInLocalFileSystem -> "not a file on the disk"
    // The editor shows cells, whose lines are not those of the JSON claude would count.
    file.extension.equals("ipynb", ignoreCase = true) -> "the lines of a notebook's cells are not those of its file"
    else -> null
}

/** Puts a reference to the editor's file and its selected lines into the message field of an open session ([putIntoSession]). */
class AddToSessionAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = fileOf(e)
        val reason = file?.let(::unreadable)
        e.presentation.isVisible = file != null
        e.presentation.isEnabled = file != null && reason == null && e.project?.basePath != null
        e.presentation.text = if (reason == null) TEXT else "$TEXT ($reason)"
    }

    /** The host's: in an injected fragment the lines would be counted within the fragment. */
    private fun fileOf(e: AnActionEvent) = e.getData(CommonDataKeys.HOST_EDITOR)?.let { FileDocumentManager.getInstance().getFile(it.document) }

    override fun actionPerformed(e: AnActionEvent) {
        val project = checkNotNull(e.project)
        val editor = checkNotNull(e.getData(CommonDataKeys.HOST_EDITOR))
        val file = checkNotNull(fileOf(e))
        // Claude reads the disk. Before the lines are counted, as saving may strip some.
        val documents = FileDocumentManager.getInstance()
        documents.saveDocument(editor.document)
        if (documents.isDocumentUnsaved(editor.document)) {
            return Messages.showErrorDialog(project, "${file.name} cannot be saved, and Claude would read it without your changes.", TEXT)
        }
        val selection = editor.selectionModel
        val lines = selectedLines(editor.document.immutableCharSequence, selection.selectionStart, selection.selectionEnd)
        val path = file.toNioPath()
        putIntoSession(project, path, { it.showInBestPositionFor(editor) }) { dir -> fileReference(path, lines, dir) }
    }
}
