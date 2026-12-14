package dev.myair.canvasview

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.myair.canvas.CanvasService
import dev.myair.editor.SessionTerminals
import dev.myair.planview.ManagerTabEditor
import java.nio.file.Path

class CanvasEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is CanvasVirtualFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = CanvasEditor(project, file as CanvasVirtualFile)
    override fun getEditorTypeId() = "myair-canvas"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * A canvas tab: the canvas page ([CanvasPanel]) beside the terminal of its manager session ([ManagerTabEditor]). A canvas
 * folder gone shows a notice and ends the manager. A `canvas.json` that cannot be read before the canvas first showed
 * shows why, starting no manager, until it can; once the canvas shows, the panel's toolbar names the error and the last
 * frame stays, the manager left running.
 */
class CanvasEditor(project: Project, private val file: CanvasVirtualFile) : ManagerTabEditor(project, file, "Canvas", "dev.myair.canvasView.split") {
    private val canvases = CanvasService.getInstance()
    private var panel: CanvasPanel? = null
    override val goneNotice = "This canvas no longer exists."

    init {
        service.subscribe(this, ::update)
        canvases.subscribe(this, ::update)
        update()
    }

    override fun nameNow() = service.folders.find(file.folderId)?.name?.takeIf { file.folderId in canvases.canvases }

    override fun readError() = canvases.canvases.getValue(file.folderId).exceptionOrNull()?.let { "Cannot read the canvas: $it" }

    override fun content() = CanvasPanel(project, file.folderId, this, ::send, ::fileRoots).also { panel = it }

    override fun render() = checkNotNull(panel).show(canvases.canvases.getValue(file.folderId))

    override fun startManager() = CanvasTabs.getInstance().startManager(file.folderId, project)

    override fun profileToCheck() = CanvasTabs.getInstance().profileToCheck(file.folderId)

    /** Whether the board is read-only: the page is told, and the panel ignores board edits and moves. */
    var readOnly: Boolean
        get() = panel?.readOnly ?: false
        set(value) { panel?.readOnly = value }

    override fun forgetManager() {
        CanvasTabs.getInstance().tabs.forgetManager(file.folderId)
    }

    override fun updateManagerCwd(cwd: Path) = CanvasTabs.getInstance().updateManagerCwd(file.folderId, cwd)

    /** Submits [text] to the manager's terminal; false while no process of it runs here, or it still starts. */
    private fun send(text: String): Boolean {
        val manager = manager ?: return false
        val terminals = SessionTerminals.getInstance()
        if (!terminals.runs(manager) || terminals.starting(manager)) return false
        return pane?.send(text) == true
    }

    /** Where a canvas may open files ([canvasFileTarget]): the folder's start directory, then the manager's working directory. */
    private fun fileRoots(): List<Path> = listOfNotNull(
        canvasStartDir(service.folders, file.folderId),
        canvases.canvases[file.folderId]?.getOrNull()?.manager?.cwd,
    ).distinct()
}

/** Show Canvas Panel on a canvas tab's menu: hides the canvas page so the manager's terminal fills the tab, or shows it again. */
class ToggleCanvasPanelAction : DumbAwareToggleAction("Show Canvas Panel", "Show or hide the canvas page beside the manager's terminal", null) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = canvasEditorOf(e) != null
    }

    override fun isSelected(e: AnActionEvent) = canvasEditorOf(e)?.contentVisible ?: true

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        checkNotNull(canvasEditorOf(e)).contentVisible = state
    }
}

/** Canvas Above Terminal on a canvas tab's menu: stacks the canvas page over the manager's terminal, its divider dragging the height, or puts them side by side again. */
class StackCanvasPanelAction : DumbAwareToggleAction("Canvas Above Terminal", "Show the canvas page above the manager's terminal instead of beside it", null) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = canvasEditorOf(e) != null
    }

    override fun isSelected(e: AnActionEvent) = canvasEditorOf(e)?.stacked ?: false

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        checkNotNull(canvasEditorOf(e)).stacked = state
    }
}

/** Read-Only Board on a canvas tab's menu: stops the user editing and moving board shapes; clicks still work. */
class ReadOnlyCanvasAction : DumbAwareToggleAction("Read-Only Board", "Prevent the user from editing and moving the board (clicks and the terminal keep working)", null) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = canvasEditorOf(e) != null
    }

    override fun isSelected(e: AnActionEvent) = canvasEditorOf(e)?.readOnly ?: false

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        checkNotNull(canvasEditorOf(e)).readOnly = state
    }
}

/** The canvas editor of the tab an action was invoked on, else null. */
private fun canvasEditorOf(e: AnActionEvent): CanvasEditor? {
    val project = e.project ?: return null
    val file = e.getData(CommonDataKeys.VIRTUAL_FILE) as? CanvasVirtualFile ?: return null
    return FileEditorManager.getInstance(project).getEditors(file).filterIsInstance<CanvasEditor>().singleOrNull()
}
