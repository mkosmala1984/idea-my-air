package dev.myair.help

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.DeprecatedVirtualFileSystem
import com.intellij.openapi.vfs.NonPhysicalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.testFramework.LightVirtualFile
import dev.myair.tabs.SingleTabFile
import dev.myair.tabs.openSingleTab

/** The My Air Help tab; one per IDE ([HelpFiles.file]), compared by identity. */
class HelpVirtualFile :
    LightVirtualFile("My Air Help", FileTypes.PLAIN_TEXT, ""),
    EditorHistoryManager.OptionallyIncluded,
    SingleTabFile {
    init {
        isWritable = false
    }

    override fun getFileSystem() = HelpFileSystem.instance

    /** `myair-help://guide`, saved with open tabs and resolved on startup. */
    override fun getPath() = PATH

    override fun isIncludedInEditorHistory(project: Project) = false

    companion object {
        const val PATH = "guide"
    }
}

/** Restores the My Air Help tab after a restart as the IDE's single [HelpVirtualFile]. */
class HelpFileSystem : DeprecatedVirtualFileSystem(), NonPhysicalFileSystem {
    override fun getProtocol() = PROTOCOL

    override fun findFileByPath(path: String): VirtualFile {
        require(path == HelpVirtualFile.PATH) { "not a help path: $path" }
        return HelpFiles.getInstance().file
    }

    override fun refresh(asynchronous: Boolean) {}
    override fun refreshAndFindFileByPath(path: String) = findFileByPath(path)

    companion object {
        const val PROTOCOL = "myair-help"

        val instance get() = VirtualFileManager.getInstance().getFileSystem(PROTOCOL) as HelpFileSystem
    }
}

/** Application service holding the singleton [HelpVirtualFile] and topic focus requests. */
@Service
class HelpFiles {
    val file = HelpVirtualFile()

    private var pendingTopicId: String? = null
    private val topicListeners = ArrayList<(String) -> Unit>()

    fun consumePendingTopicId(): String? {
        val id = pendingTopicId
        pendingTopicId = null
        return id
    }

    fun requestTopic(topicId: String) {
        if (topicListeners.isEmpty()) {
            pendingTopicId = topicId
        } else {
            topicListeners.toList().forEach { it(topicId) }
        }
    }

    fun addTopicListener(listener: (String) -> Unit) {
        topicListeners += listener
    }

    fun removeTopicListener(listener: (String) -> Unit) {
        topicListeners -= listener
    }

    companion object {
        fun getInstance(): HelpFiles = service()
    }
}

/** Opens the My Air Help tab (or focuses the window already showing it), optionally jumping to [topicId]. */
fun openHelp(project: Project?, topicId: String? = null) {
    val files = HelpFiles.getInstance()
    if (topicId != null) {
        files.requestTopic(topicId)
    }
    openSingleTab(files.file, project)
}

/** Tools menu action opening the My Air Help tab. */
class OpenHelpAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) = openHelp(e.project)
}
