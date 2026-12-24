package dev.myair.planview

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.bind
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import dev.myair.actions.MODELS
import dev.myair.actions.OWN_SETTING
import dev.myair.actions.parseDisabledMcpServers
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ClaudeProject
import dev.myair.store.EFFORTS
import dev.myair.store.PERMISSION_MODES
import dev.myair.store.ThreadStartMode
import dev.myair.toolwindow.folderNameProblem
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.reflect.KMutableProperty0

private fun lines(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

/** [text] as an existing directory, null when it is none. */
private fun directory(text: String): Path? = try {
    Path.of(text.trim()).takeIf { text.isNotBlank() && it.isAbsolute && it.isDirectory() }
} catch (_: InvalidPathException) {
    null
}

private fun Panel.startModeRows(mode: KMutableProperty0<ThreadStartMode>) = buttonsGroup("Threads are started by:") {
    row { radioButton("The coordinator, as it sees fit", ThreadStartMode.AUTO) }
    row { radioButton("You: the coordinator proposes them", ThreadStartMode.PROPOSE) }
}.bind(mode)

/** Edits [settings] of a Claude project; [note] stands above the fields. */
class ProjectSettingsDialog(project: Project, dialogTitle: String, private val settings: ClaudeProject, ok: String, private val note: String? = null) : DialogWrapper(project) {
    private var start = settings.start
    private var maxThreads = settings.maxThreads
    private var base = settings.base.orEmpty()
    private var model: String? = settings.model.orEmpty()
    private var effort: String? = settings.effort.orEmpty()
    private var permissionMode: String? = settings.permissionMode
    private var addDirs = settings.addDirs.joinToString("\n")
    private var disabledMcp = settings.disabledMcpServers.joinToString("\n")

    init {
        title = dialogTitle
        setOKButtonText(ok)
        init()
    }

    override fun createCenterPanel() = panel {
        note?.let { row { comment(it, MAX_LINE_LENGTH_WORD_WRAP) } }
        startModeRows(::start)
        row("Working at once:") {
            spinner(1..ClaudeProject.MAX_THREADS).bindIntValue(::maxThreads).comment("Each thread is a whole Claude Code session and uses your limits as one.")
        }
        group("New Threads") {
            row("Base branch:") { textField().bindText(::base).align(AlignX.FILL).comment("Empty: the repository's default branch.") }
            row("Model:") {
                comboBox((listOf("") + MODELS + listOfNotNull(model)).distinct(), textListCellRenderer { it?.ifEmpty { OWN_SETTING } })
                    .applyToComponent { isEditable = true }.bindItem(::model).comment("An alias, or a model's full name typed in. Empty: claude's own setting.")
            }
            row("Effort:") { comboBox(listOf("") + EFFORTS, textListCellRenderer { it?.ifEmpty { OWN_SETTING } }).bindItem(::effort) }
            row("Permission mode:") { comboBox(PERMISSION_MODES).bindItem(::permissionMode) }
            row("Other directories:") {
                textArea().bindText(::addDirs).rows(2).align(AlignX.FILL).comment("One per line, each passed to --add-dir.").validationOnApply { area ->
                    lines(area.text).firstOrNull { directory(it) == null }?.let { error("No such directory: $it") }
                }
            }
            row("Disable MCP servers:") { textArea().bindText(::disabledMcp).rows(2).align(AlignX.FILL).comment("One server name per line.") }
        }
    }

    /** The settings as edited, or null when cancelled. */
    fun ask(): ClaudeProject? {
        if (!showAndGet()) return null
        return settings.copy(
            start = start, maxThreads = maxThreads, base = base.trim().ifEmpty { null }, model = model?.trim()?.ifEmpty { null }, effort = effort?.ifEmpty { null },
            permissionMode = checkNotNull(permissionMode), addDirs = lines(addDirs), disabledMcpServers = parseDisabledMcpServers(disabledMcp),
        )
    }
}

/** Asks for the name of the Claude project, a plan folder under [parentId], that a session titled [sessionTitle] becomes, and who starts its threads. */
class TurnIntoProjectDialog(project: Project, private val parentId: String?, sessionTitle: String, private val note: String) : DialogWrapper(project) {
    private var name = sessionTitle
    private var start = ThreadStartMode.AUTO

    init {
        title = "Turn into Claude Project"
        setOKButtonText("Turn")
        init()
    }

    override fun createCenterPanel() = panel {
        row { comment(note, MAX_LINE_LENGTH_WORD_WRAP) }
        row("Name:") {
            textField().bindText(::name).align(AlignX.FILL).focused().validationOnApply {
                folderNameProblem(ClaudeSessionsService.getInstance().folders, parentId, it.text, null)?.let(::error)
            }
        }
        startModeRows(::start)
    }

    /** The name and start mode entered, or null when cancelled. */
    fun ask(): Pair<String, ThreadStartMode>? = if (showAndGet()) name.trim() to start else null
}

/** What New Claude Project... asks for. */
data class NewClaudeProject(val name: String, val goal: String?, val dir: Path, val start: ThreadStartMode)

/** Asks for a new Claude project, a plan folder under [parentId]; [defaultDir] is where its sessions would start anyway. */
class NewClaudeProjectDialog(project: Project, private val parentId: String?, defaultDir: Path) : DialogWrapper(project) {
    private var name = ""
    private var goal = ""
    private var dir = defaultDir.toString()
    private var start = ThreadStartMode.AUTO

    init {
        title = "New Claude Project"
        setOKButtonText("Create")
        init()
    }

    override fun createCenterPanel() = panel {
        row { comment("A plan whose manager coordinates: it hands the plan's tasks to threads, Claude Code sessions working at the same time, each in its own worktree and branch.", MAX_LINE_LENGTH_WORD_WRAP) }
        row("Name:") {
            textField().bindText(::name).align(AlignX.FILL).focused().validationOnApply {
                folderNameProblem(ClaudeSessionsService.getInstance().folders, parentId, it.text, null)?.let(::error)
            }
        }
        row("Goal:") { textArea().bindText(::goal).rows(5).align(AlignX.FILL).comment("What is true once the project is finished; every thread reads it. Markdown.") }
        row("Directory:") {
            textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Project Directory")).bindText(::dir).align(AlignX.FILL)
                .comment("Where the coordinator and the threads start; in a git repository each thread gets a worktree.")
                .validationOnApply { if (directory(it.text) == null) error("No such directory") else null }
        }
        startModeRows(::start)
    }

    /** What was entered, or null when cancelled. */
    fun ask(): NewClaudeProject? =
        if (showAndGet()) NewClaudeProject(name.trim(), goal.trim().ifEmpty { null }, checkNotNull(directory(dir)), start) else null
}
