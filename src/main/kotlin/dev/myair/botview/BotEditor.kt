package dev.myair.botview

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.myair.bots.BotService
import dev.myair.planview.ManagerTabEditor
import java.nio.file.Path

class BotEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is BotVirtualFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = BotEditor(project, file as BotVirtualFile)
    override fun getEditorTypeId() = "myair-bot"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * A bot tab: [BotPanel] (Overview & Runs, Soul & Memory, Triggers & Settings) beside the terminal of its manager
 * session ([ManagerTabEditor]).
 */
class BotEditor(project: Project, private val file: BotVirtualFile) : ManagerTabEditor(project, file, "Bot", "dev.myair.botView.split") {
    private val bots = BotService.getInstance()
    private var panel: BotPanel? = null
    override val goneNotice = "This bot no longer exists."

    init {
        service.subscribe(this, ::update)
        bots.subscribe(this, ::update)
        update()
    }

    override fun nameNow() = service.folders.find(file.folderId)?.name?.takeIf { file.folderId in bots.bots }

    override fun readError() = bots.bots.getValue(file.folderId).exceptionOrNull()?.let { "Cannot read the bot: $it" }

    override fun content() = BotPanel(project, file.folderId, this).also { panel = it }

    override fun render() = checkNotNull(panel).show(bots.bots.getValue(file.folderId))

    override fun startManager() = BotTabs.getInstance().startManager(file.folderId, project)

    override fun profileToCheck() = BotTabs.getInstance().profileToCheck(file.folderId)

    override fun forgetManager() {
        BotTabs.getInstance().tabs.forgetManager(file.folderId)
    }

    override fun updateManagerCwd(cwd: Path) = BotTabs.getInstance().updateManagerCwd(file.folderId, cwd)
}
