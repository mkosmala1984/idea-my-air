package dev.myair.botview

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.util.ui.JBUI
import dev.myair.bots.BOT_TEMPLATES
import dev.myair.bots.BotService
import dev.myair.bots.BotTemplate
import dev.myair.bots.botFromTemplate
import dev.myair.canvas.CanvasService
import dev.myair.editor.BOT_ICON
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.folders.SessionFolders
import dev.myair.review.ReviewService
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.PlanManager
import dev.myair.store.Profile
import dev.myair.store.ProfileStore
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import javax.swing.JButton
import javax.swing.JComponent
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * The folder a bot started from [place] goes in (null: top level): [place] itself when plain, or beside the outermost
 * plan, review, canvas, or bot folder containing [place] (since a bot lies in none of those).
 */
fun botParent(
    structure: SessionFolders, reviews: Set<String>, canvases: Set<String>, bots: Set<String>, place: String?,
): String? {
    if (place == null) return null
    require(structure.find(place) != null) { "folder $place is gone" }
    val holder = structure.ancestry(place).firstOrNull { it.plan != null || it.id in reviews || it.id in canvases || it.id in bots } ?: return place
    return structure.ancestry(holder.id).dropLast(1).lastOrNull()?.id
}

/** `Bot: <name>`, trimmed, `/` replaced by `-`; a name taken under [parent] gets ` (2)`, ` (3)`... */
fun botFolderName(structure: SessionFolders, parent: String?, name: String): String {
    val base = "Bot: ${name.trim().replace('/', '-')}"
    return (sequenceOf(base) + generateSequence(2) { it + 1 }.map { "$base ($it)" }).first { !structure.nameTaken(parent, it) }
}

/**
 * Creates the bot directory (`bot.json`, `SOUL.md`, `MEMORY.md`), adds its folder `Bot: <name>`, files the manager
 * session, and opens the bot tab. EDT.
 */
fun startBot(
    project: Project,
    name: String,
    place: String?,
    template: BotTemplate,
    soul: String,
    memory: String,
    dir: Path,
    profile: Profile,
    worktree: Boolean,
    base: String?,
) {
    ThreadingAssertions.assertEventDispatchThread()
    val service = ClaudeSessionsService.getInstance()
    val reviews = ReviewService.getInstance().onDiskIds
    val canvases = CanvasService.getInstance().onDiskIds
    val bots = BotService.getInstance().onDiskIds
    val parent = botParent(service.folders, reviews, canvases, bots, place)
    val folderId = UUID.randomUUID().toString()
    val managerId = UUID.randomUUID().toString()
    val manager = PlanManager(managerId, dir, dir, profile.name)
    val config = botFromTemplate(
        template = template,
        dir = dir.toString(),
        profile = profile.name,
        worktree = worktree,
        base = base,
        now = Instant.now(),
    ).copy(manager = manager)
    BotService.getInstance().create(folderId, config, soul, memory)
    service.updateFolders(ChangeSource.UI) { structure ->
        check(botParent(structure, reviews, canvases, bots, place) == parent) { "the place of bot $name changed meanwhile" }
        structure.createFolder(parent, folderId, botFolderName(structure, parent, name)).assign(managerId, folderId)
    }
    BotOpener.open(project, folderId)
}

/** Dialog for creating a new bot from a built-in template or an imported `SOUL.md` file. */
class NewBotDialog(
    private val project: Project,
    defaultDir: Path,
) : DialogWrapper(project) {
    private val templateCombo = ComboBox(BOT_TEMPLATES.toTypedArray()).apply {
        renderer = SimpleListCellRenderer.create("") { it.name }
    }
    private val summaryLabel = JBLabel()
    private val nameField = JBTextField(BOT_TEMPLATES.first().name)
    private val dirField = JBTextField(defaultDir.toString())
    private val profiles = ProfileStore.getInstance().all()
    private val profileCombo = ComboBox(profiles.map { it.name }.toTypedArray()).apply {
        selectedItem = DEFAULT_PROFILE
    }
    private val worktreeCheck = JBCheckBox("Run triggers in an isolated git worktree", BOT_TEMPLATES.first().defaultWorktree)
    private val baseField = JBTextField("")
    private val soulPreview = JBTextArea(BOT_TEMPLATES.first().soul, 10, 52).apply {
        lineWrap = true
        wrapStyleWord = true
    }
    private var importedMemory: String? = null
    private var customNameEdited = false

    init {
        title = "New Bot"
        summaryLabel.text = BOT_TEMPLATES.first().summary
        init()
    }

    override fun createCenterPanel(): JComponent {
        val importBtn = JButton("Import SOUL.md…").apply {
            addActionListener { importSoulFile() }
        }
        templateCombo.addActionListener {
            val t = templateCombo.selectedItem as BotTemplate
            summaryLabel.text = t.summary
            if (!customNameEdited) nameField.text = t.name
            worktreeCheck.isSelected = t.defaultWorktree
            soulPreview.text = t.soul
            importedMemory = null
        }
        nameField.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) { markEdited() }
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) { markEdited() }
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) { markEdited() }
            private fun markEdited() {
                val t = templateCombo.selectedItem as BotTemplate
                customNameEdited = nameField.text.trim() != t.name
            }
        })
        return panel {
            row("Template:") {
                cell(templateCombo).align(AlignX.FILL).resizableColumn()
                cell(importBtn)
            }
            row("") { cell(summaryLabel) }
            row("Name:") { cell(nameField).align(AlignX.FILL) }
            row("Working dir:") { cell(dirField).align(AlignX.FILL) }
            if (profiles.size > 1) {
                row("Profile:") { cell(profileCombo).align(AlignX.FILL) }
            }
            row { cell(worktreeCheck) }
            row("Base branch:") {
                cell(baseField).align(AlignX.FILL)
                    .comment("Optional; leave blank to use the repository's default branch.")
            }
            row("SOUL.md:") {
                cell(JBScrollPane(soulPreview)).align(Align.FILL)
            }.resizableRow()
        }.apply {
            preferredSize = JBUI.size(620, 480)
        }
    }

    private fun importSoulFile() {
        val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("md").withTitle("Select SOUL.md (Orca / OpenClaw)")
        val chosen = FileChooser.chooseFile(descriptor, project, null) ?: return
        val path = chosen.toNioPath()
        val importedSoul = path.readText()
        val siblingMemory = path.resolveSibling("MEMORY.md").takeIf { it.exists() }?.readText()
        templateCombo.selectedItem = BOT_TEMPLATES.last() // Custom Bot (triggers listener first)
        soulPreview.text = importedSoul
        importedMemory = siblingMemory
        val folderName = path.parent?.fileName?.toString()?.takeIf { it.isNotBlank() }
        if (folderName != null && !customNameEdited) nameField.text = folderName
    }

    override fun doValidate(): ValidationInfo? {
        if (nameField.text.isBlank()) return ValidationInfo("Name cannot be empty", nameField)
        val d = dirField.text.trim()
        if (d.isEmpty() || !Path.of(d).exists()) return ValidationInfo("Working directory must exist", dirField)
        return null
    }

    val selectedTemplate: BotTemplate get() = templateCombo.selectedItem as BotTemplate
    val botName: String get() = nameField.text.trim()
    val botDir: Path get() = Path.of(dirField.text.trim())
    val selectedProfile: Profile get() = ProfileStore.getInstance().byName((profileCombo.selectedItem as? String) ?: DEFAULT_PROFILE)
    val useWorktree: Boolean get() = worktreeCheck.isSelected
    val baseBranch: String? get() = baseField.text.trim().takeIf { it.isNotEmpty() }
    val soulText: String get() = soulPreview.text
    val memoryText: String get() = importedMemory ?: selectedTemplate.memory
}

/** `New Bot...` on the Sessions tree popup menu. */
class NewBotAction(
    private val place: () -> String?,
    private val visible: () -> Boolean,
    private val enabled: () -> Boolean,
) : DumbAwareAction("New Bot...", "Create an autonomous bot folder with SOUL.md, MEMORY.md, and scheduled triggers", BOT_ICON) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isVisible = visible()
        e.presentation.isEnabled = visible() && enabled()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val from = place()
        val startDir = from?.let { ClaudeSessionsService.getInstance().folders.startFolder(it)?.startDir?.let(Path::of) } ?: projectBase(project)
        val dialog = NewBotDialog(project, startDir)
        if (!dialog.showAndGet()) return
        startBot(
            project = project,
            name = dialog.botName,
            place = from,
            template = dialog.selectedTemplate,
            soul = dialog.soulText,
            memory = dialog.memoryText,
            dir = dialog.botDir,
            profile = dialog.selectedProfile,
            worktree = dialog.useWorktree,
            base = dialog.baseBranch,
        )
    }
}

/** `New Bot...` in the Tools menu. */
class NewBotToolsAction : DumbAwareAction("New Bot...", "Create an autonomous bot folder with SOUL.md, MEMORY.md, and scheduled triggers", BOT_ICON) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.basePath != null && ClaudeSessionsService.getInstance().foldersError == null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val dialog = NewBotDialog(project, projectBase(project))
        if (!dialog.showAndGet()) return
        startBot(
            project = project,
            name = dialog.botName,
            place = null,
            template = dialog.selectedTemplate,
            soul = dialog.soulText,
            memory = dialog.memoryText,
            dir = dialog.botDir,
            profile = dialog.selectedProfile,
            worktree = dialog.useWorktree,
            base = dialog.baseBranch,
        )
    }
}
