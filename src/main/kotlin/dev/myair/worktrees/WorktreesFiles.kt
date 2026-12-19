package dev.myair.worktrees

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
import dev.myair.service.ClaudeSessionsService
import dev.myair.tabs.SingleTabFile
import dev.myair.tabs.openSingleTab
import java.nio.file.Path

/** Focus request passed when opening the Worktrees Manager from a specific worktree or project row. */
data class WorktreeFocusRequest(
    val worktreePath: Path? = null,
    val projectRoot: Path? = null,
    val extraCandidateDirs: Collection<Path> = emptyList(),
)

/** The Worktrees Manager tab; one per IDE ([WorktreesFiles.file]), compared by identity. */
class WorktreesVirtualFile :
    LightVirtualFile("Worktrees", FileTypes.PLAIN_TEXT, ""),
    EditorHistoryManager.OptionallyIncluded,
    SingleTabFile {
    init {
        isWritable = false
    }

    override fun getFileSystem() = WorktreesFileSystem.instance

    /** `myair-worktrees://manager`, saved with open tabs and resolved on startup. */
    override fun getPath() = PATH

    override fun isIncludedInEditorHistory(project: Project) = false

    companion object {
        const val PATH = "manager"
    }
}

/** Restores the Worktrees Manager tab after a restart as the IDE's single [WorktreesVirtualFile]. */
class WorktreesFileSystem : DeprecatedVirtualFileSystem(), NonPhysicalFileSystem {
    override fun getProtocol() = PROTOCOL

    override fun findFileByPath(path: String): VirtualFile {
        require(path == WorktreesVirtualFile.PATH) { "not a worktrees path: $path" }
        ClaudeSessionsService.getInstance()
        return WorktreesFiles.getInstance().file
    }

    override fun refresh(asynchronous: Boolean) {}
    override fun refreshAndFindFileByPath(path: String) = findFileByPath(path)

    companion object {
        const val PROTOCOL = "myair-worktrees"

        val instance get() = VirtualFileManager.getInstance().getFileSystem(PROTOCOL) as WorktreesFileSystem
    }
}

/** Application service holding the singleton [WorktreesVirtualFile] and coordinating focus requests. */
@Service
class WorktreesFiles {
    val file = WorktreesVirtualFile()

    private var pendingFocus: WorktreeFocusRequest? = null
    private val focusListeners = ArrayList<(WorktreeFocusRequest) -> Unit>()

    fun consumePendingFocus(): WorktreeFocusRequest? {
        val req = pendingFocus
        pendingFocus = null
        return req
    }

    fun requestFocus(request: WorktreeFocusRequest) {
        if (focusListeners.isEmpty()) {
            pendingFocus = request
        } else {
            focusListeners.toList().forEach { it(request) }
        }
    }

    fun addFocusListener(listener: (WorktreeFocusRequest) -> Unit) {
        focusListeners += listener
    }

    fun removeFocusListener(listener: (WorktreeFocusRequest) -> Unit) {
        focusListeners -= listener
    }

    companion object {
        fun getInstance(): WorktreesFiles = service()
    }
}

/** Opens the Worktrees Manager tab (or brings forward the window showing it), optionally focusing a worktree. */
fun openWorktreesManager(
    project: Project?,
    focusWorktree: Path? = null,
    projectRoot: Path? = null,
    extraCandidateDirs: Collection<Path> = emptyList(),
) {
    val files = WorktreesFiles.getInstance()
    if (focusWorktree != null || projectRoot != null || extraCandidateDirs.isNotEmpty()) {
        files.requestFocus(
            WorktreeFocusRequest(
                worktreePath = focusWorktree?.toAbsolutePath()?.normalize(),
                projectRoot = projectRoot?.toAbsolutePath()?.normalize(),
                extraCandidateDirs = extraCandidateDirs,
            ),
        )
    }
    openSingleTab(files.file, project)
}

/** Tools menu / toolbar action that opens the Worktrees Manager tab. */
class OpenWorktreesAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) = openWorktreesManager(e.project)
}
