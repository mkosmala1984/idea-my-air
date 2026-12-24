package dev.myair.botview

import dev.myair.planview.folderTabIcon
import com.intellij.ide.FileIconProvider
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.myair.service.ClaudeSessionsService
import javax.swing.Icon

/** A bot tab is titled with its folder's name, following renames; "Bot" once the folder is gone. */
class BotTabTitleProvider : EditorTabTitleProvider, DumbAware {
    override fun getEditorTabTitle(project: Project, file: VirtualFile) =
        (file as? BotVirtualFile)?.let { ClaudeSessionsService.getInstance().folders.find(it.folderId)?.name ?: "Bot" }
}

/** A bot tab has its folder's icon in the tree. */
class BotFileIconProvider : FileIconProvider, DumbAware {
    override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? = (file as? BotVirtualFile)?.let(::folderTabIcon)
}
