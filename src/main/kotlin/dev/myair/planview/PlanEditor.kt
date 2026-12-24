package dev.myair.planview

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBScrollPane
import dev.myair.editor.SessionTerminals
import dev.myair.projects.ProjectsService
import java.nio.file.Path
import javax.swing.ScrollPaneConstants

class PlanEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is PlanVirtualFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = PlanEditor(project, file as PlanVirtualFile)
    override fun getEditorTypeId() = "myair-plan"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** A plan tab: the plan ([PlanPanel]) beside the terminal of its manager session ([ManagerTabEditor]). */
class PlanEditor(project: Project, private val file: PlanVirtualFile) : ManagerTabEditor(project, file, "Plan", "dev.myair.planView.split") {
    private val projects = ProjectsService.getInstance()
    private var panel: PlanPanel? = null
    override val goneNotice = "This plan no longer exists."

    init {
        service.subscribe(this, ::update)
        projects.subscribe(this, ::update)
        projects.watchBranches(file.folderId, this)
        update()
    }

    override fun nameNow() = service.folders.find(file.folderId)?.takeIf { it.plan != null }?.name

    override fun content() = JBScrollPane(
        PlanPanel(
            project, file.folderId, this,
            pane = { pane },
            managerRuns = { manager?.let(SessionTerminals.getInstance()::runs) == true },
            managerId = { manager?.sessionId },
        ).also { panel = it },
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    )

    override fun render() = checkNotNull(panel).show(checkNotNull(planViewOf(service.folders, file.folderId, service.sessions, manager?.sessionId, projects.view(file.folderId))))

    override fun startManager() = PlanFiles.getInstance().startManager(checkNotNull(service.folders.find(file.folderId)), service.folders, project)

    override fun profileToCheck() = PlanFiles.getInstance().profileToCheck(file.folderId)

    override fun forgetManager() = PlanFiles.getInstance().forgetManager(file.folderId)

    override fun updateManagerCwd(cwd: Path) = PlanFiles.getInstance().updateManagerCwd(file.folderId, cwd)
}
