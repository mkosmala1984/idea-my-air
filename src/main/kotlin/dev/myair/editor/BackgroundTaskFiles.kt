package dev.myair.editor

import com.intellij.icons.AllIcons
import com.intellij.ide.FileIconProvider
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.DeprecatedVirtualFileSystem
import com.intellij.openapi.vfs.NonPhysicalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.testFramework.LightVirtualFile
import dev.myair.claude.BackgroundTask
import dev.myair.claude.ClaudeSession
import dev.myair.service.ClaudeSessionsService
import dev.myair.toolwindow.BackgroundTaskVisualState
import dev.myair.toolwindow.backgroundVisualState
import java.beans.PropertyChangeListener
import javax.swing.Icon
import javax.swing.JComponent

/** Status-aware icon for a [BackgroundTask], shared by the tree, Session Context card, and viewer tabs. */
fun backgroundTaskIcon(task: BackgroundTask, live: Boolean): Icon = when (backgroundVisualState(task, live)) {
    BackgroundTaskVisualState.RUNNING -> when (task.kind) {
        BackgroundTask.Kind.SHELL -> AllIcons.Nodes.Console
        BackgroundTask.Kind.MONITOR -> AllIcons.Actions.Show
        BackgroundTask.Kind.AGENT -> AllIcons.Actions.Execute
        BackgroundTask.Kind.WORKFLOW -> AllIcons.Actions.RunAll
    }
    BackgroundTaskVisualState.COMPLETED -> AllIcons.RunConfigurations.TestPassed
    BackgroundTaskVisualState.FAILED -> AllIcons.RunConfigurations.TestError
    BackgroundTaskVisualState.STOPPED -> AllIcons.RunConfigurations.TestIgnored
}

/** Virtual file for a background task viewer tab (`myair-bg-task://<sessionId>/<taskId>`). */
class BackgroundTaskVirtualFile(
    val sessionId: String,
    val taskId: String,
    initialTitle: String,
) : LightVirtualFile(initialTitle, FileTypes.PLAIN_TEXT, ""), EditorHistoryManager.OptionallyIncluded {
    init {
        isWritable = false
    }

    override fun getFileSystem() = BackgroundTaskFileSystem.instance

    override fun getPath() = "$sessionId/$taskId"

    override fun isIncludedInEditorHistory(project: Project) = false

    override fun equals(other: Any?): Boolean =
        other is BackgroundTaskVirtualFile && sessionId == other.sessionId && taskId == other.taskId

    override fun hashCode(): Int = 31 * sessionId.hashCode() + taskId.hashCode()
}

/** Non-physical file system for [BackgroundTaskVirtualFile]. */
class BackgroundTaskFileSystem : DeprecatedVirtualFileSystem(), NonPhysicalFileSystem {
    override fun getProtocol() = PROTOCOL

    override fun findFileByPath(path: String): VirtualFile? {
        val slash = path.indexOf('/')
        if (slash <= 0 || slash == path.lastIndex) return null
        val sessionId = path.substring(0, slash)
        val taskId = path.substring(slash + 1)
        val task = ClaudeSessionsService.getInstance().sessions
            .firstOrNull { it.id == sessionId }
            ?.background?.firstOrNull { it.id == taskId }
        return BackgroundTaskVirtualFile(sessionId, taskId, task?.description ?: taskId)
    }

    override fun refresh(asynchronous: Boolean) {}
    override fun refreshAndFindFileByPath(path: String) = findFileByPath(path)

    companion object {
        const val PROTOCOL = "myair-bg-task"

        val instance get() = VirtualFileManager.getInstance().getFileSystem(PROTOCOL) as BackgroundTaskFileSystem
    }
}

class BackgroundTaskEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is BackgroundTaskVirtualFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        BackgroundTaskEditor(project, file as BackgroundTaskVirtualFile)
    override fun getEditorTypeId() = "myair-bg-task"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

class BackgroundTaskEditor(
    project: Project,
    private val file: BackgroundTaskVirtualFile,
) : UserDataHolderBase(), FileEditor {
    private val view = BackgroundTaskView(project, file.sessionId, file.taskId, this).also {
        Disposer.register(this, it)
    }

    override fun getComponent(): JComponent = view
    override fun getPreferredFocusedComponent(): JComponent = view
    override fun getName() = "Background Task"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}
}

class BackgroundTaskFileIconProvider : FileIconProvider, DumbAware {
    override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? {
        if (file !is BackgroundTaskVirtualFile) return null
        val service = ClaudeSessionsService.getInstance()
        val session = service.sessions.firstOrNull { it.id == file.sessionId } ?: return AllIcons.Actions.Execute
        val task = session.background.firstOrNull { it.id == file.taskId } ?: return AllIcons.Actions.Execute
        return backgroundTaskIcon(task, session.id in service.live)
    }
}

class BackgroundTaskTabTitleProvider : EditorTabTitleProvider, DumbAware {
    override fun getEditorTabTitle(project: Project, file: VirtualFile): String? {
        if (file !is BackgroundTaskVirtualFile) return null
        val task = ClaudeSessionsService.getInstance().sessions
            .firstOrNull { it.id == file.sessionId }
            ?.background?.firstOrNull { it.id == file.taskId }
        val title = task?.description ?: file.name
        return if (title.length <= 36) title else title.take(35) + "…"
    }
}

/** Opens a background task in a dedicated [BackgroundTaskEditor] tab, reusing an already-open tab for the same task. */
object BackgroundTaskOpener {
    fun open(project: Project, session: ClaudeSession, task: BackgroundTask) {
        val manager = FileEditorManager.getInstance(project)
        val existing = manager.openFiles.filterIsInstance<BackgroundTaskVirtualFile>()
            .firstOrNull { it.sessionId == session.id && it.taskId == task.id }
        val file = existing ?: BackgroundTaskVirtualFile(session.id, task.id, task.description)
        manager.openFile(file, true)
    }
}
