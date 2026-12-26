package dev.myair.prompt

import dev.myair.editor.PLAN_ICON
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.impl.EditorEmptyStateComponentProvider
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.fileEditor.impl.EditorsSplitters
import com.intellij.openapi.fileEditor.impl.buildEditorEmptyStateComponentOnUiThread
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.util.PopupUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.actions.Git
import dev.myair.actions.GitRepo
import dev.myair.actions.MODELS
import dev.myair.actions.baseChoices
import dev.myair.actions.recentBases
import dev.myair.actions.startPreset
import dev.myair.actions.startVariantFanOut
import dev.myair.actions.summary
import dev.myair.actions.variantLabel
import dev.myair.store.Variant
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import javax.swing.BoxLayout
import java.awt.FlowLayout
import dev.myair.editor.CLAUDE_ICON
import dev.myair.editor.PlanStart
import dev.myair.editor.projectBase
import dev.myair.service.LatestRead
import dev.myair.service.gitWorktrees
import com.intellij.util.concurrency.AppExecutorUtil
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.EFFORTS
import dev.myair.store.ProfileStore
import dev.myair.store.Preset
import dev.myair.store.PresetStore
import dev.myair.editor.projectIcon
import com.intellij.ide.RecentProjectsManagerBase
import com.intellij.openapi.project.ProjectManager
import kotlin.io.path.isDirectory
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagLayout
import java.awt.Point
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.nio.file.Path
import java.time.Instant
import javax.swing.JComponent
import javax.swing.JPanel

/** The choices of the last start, so the next panel opens on them, and under `.draft` a message not yet sent. */
private const val LAST = "dev.myair.prompt"

/**
 * Where the session works: the configuration's directory, a new worktree on the base, or on a new branch off it, or a
 * worktree of the project made before.
 */
private enum class Workspace(
    val text: String, val description: String, val worktree: Boolean, val newBranch: Boolean, val existing: Boolean,
) {
    CHECKOUT("Checkout", "the project's folder as it is", false, false, false),
    WORKTREE("New worktree", "the base checked out in a new worktree, or in the free one that holds it already", true, false, false),
    NEW_BRANCH("New branch", "a new branch off the base, in a new worktree", true, true, false),
    EXISTING("Existing worktree", "a worktree of the project made before", false, false, true);

    companion object {
        fun of(choice: Choice) =
            entries.single { it.worktree == choice.worktree && it.newBranch == choice.newBranch && it.existing == choice.existing }
    }
}

/** A linked worktree of the project and the branch checked out there, none when detached. */
private data class Worktree(val path: Path, val branch: String?)

/**
 * The repository of the configuration's directory: its branches, the one checked out, and its linked worktrees whose
 * folders exist, newest first.
 */
private data class Repo(val git: GitRepo, val current: String, val worktrees: List<Worktree>)

private fun repoOf(dir: Path): Repo {
    val git = Git.repo(dir)
    val worktrees = gitWorktrees(git.mainRoot).filter { it.path.isDirectory() }.sortedByDescending { it.created }
    return Repo(git, Git.currentBranch(dir), worktrees.map { Worktree(it.path, Git.headBranch(it.path)) })
}

/**
 * A first message and how the session starts: a configuration (Default, then `presets.json`), the model, the effort,
 * the workspace (the configuration's directory, or a new worktree off a base branch) and that base. A configuration
 * sets the rest; each may then be changed, and the next panel opens on the last start's choices, or on the message
 * typed and not sent with the choices it was typed with. Enter starts it,
 * Shift+Enter breaks the line, and an empty message starts the session without one. [started] runs before the session
 * starts, with the message already taken. Opened [from] a configuration, it starts on that configuration with its
 * prompt typed in, and leaves the stored draft alone until the message is changed.
 */
/** Origin metadata when [PromptPanel] opens to preview/edit a distilled continuation handoff. */
data class ContinueOrigin(
    val sessionProject: Path,
    val cwd: Path,
    val folderId: String?,
    val planStart: PlanStart?,
    val initialPrompt: String,
)

class PromptPanel(
    private val project: Project,
    private val started: () -> Unit,
    from: Preset? = null,
    private val continueOrigin: ContinueOrigin? = null,
    initialFanOut: Boolean = false,
) : JPanel(VerticalLayout(0)) {
    val prompt = JBTextArea(if (continueOrigin != null) 12 else 3, 60).apply {
        font = JBUI.Fonts.label().biggerOn(1f)
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        border = JBUI.Borders.empty()
        emptyText.text = "First message to Claude, or nothing; paste images with Ctrl+V"
    }
    private val read = PresetStore.INSTANCE.read()
    private val presets = listOf(DEFAULT_PRESET) + read.getOrDefault(emptyList())
    private val draft = if (from == null && continueOrigin == null) loadDraft() else null
    private var choice = when {
        continueOrigin != null -> {
            val basePreset = from ?: DEFAULT_PRESET
            val inWorktree = continueOrigin.cwd != continueOrigin.sessionProject
            choiceOf(basePreset).copy(
                worktree = false,
                newBranch = false,
                existing = inWorktree,
                project = continueOrigin.sessionProject.toString(),
            )
        }
        from != null -> choiceOf(from).let { if (initialFanOut && from.variants.size >= 2) it.withFanOut(true) else it }
        else -> opening(presets, loadChoice(LAST), draft)
    }
    private val selectedVariants = LinkedHashSet<Variant>().apply { addAll(choice.preset.variants) }
    private val message: MessageDraft
    private var repo: Result<Repo>? = null
    private var base: String? = null

    /** The existing worktree picked, kept while it is among those read, else the newest. */
    private var existingDir: Path? = continueOrigin?.cwd?.takeIf { it != continueOrigin.sessionProject }

    /** Reads the repository of a configuration's directory into [repo], keeping the base while it is among its branches. */
    private val repoReads = LatestRead.onPool<Path, Repo>(
        AppExecutorUtil.getAppExecutorService(), { ModalityState.stateForComponent(this) }, ::repoOf,
    ) { _, read ->
        repo = read
        read.getOrNull()?.let {
            base = base?.takeIf { b -> b in it.git.branches } ?: choicesOf(it).let { c -> c.items[c.selected] }
            existingDir = existingDir?.takeIf { d -> it.worktrees.any { w -> w.path == d } } ?: it.worktrees.firstOrNull()?.path
        }
        update(choice)
    }

    private val presetChip = Chip(AllIcons.Actions.Lightning) { chip ->
        choose(chip, presets, choice.preset, { it.name }, { it.summary() }) {
            message.set(switchedMessage(prompt.text, choice.preset, it))
            selectedVariants.clear()
            selectedVariants.addAll(it.variants)
            val picked = choiceOf(it).copy(plan = choice.plan)
            selectPreset(if (continueOrigin == null) picked else inPlaceOf(choice, picked))
        }
    }
    private val variantsChip = Chip(AllIcons.Vcs.Branch) { chip -> chooseVariants(chip) }
    private val modelChip = Chip(CLAUDE_ICON) { chip ->
        choose(chip, (MODELS + choice.model).distinct(), choice.model, ::modelLabel) { update(choice.copy(model = it)) }
    }
    private val effortChip = Chip(AllIcons.Actions.ProfileCPU) { chip ->
        choose(chip, EFFORTS, choice.effort, { it.replaceFirstChar(Char::uppercase) }) { update(choice.copy(effort = it)) }
    }
    private val profileChip = Chip(AllIcons.General.User) { chip ->
        choose(chip, ProfileStore.getInstance().all().map { it.name }, choice.profile, ::profileLabel) { update(choice.copy(profile = it)) }
    }
    private val workspaceChip = Chip(null) { chip ->
        val options = if (choice.fanOut) listOf(Workspace.WORKTREE, Workspace.NEW_BRANCH) else Workspace.entries
        choose(chip, options, Workspace.of(choice), { it.text }, { it.description }, title = "Workspace") {
            update(choice.copy(worktree = it.worktree, newBranch = it.newBranch, existing = it.existing))
        }
    }
    private val branchName = JBTextField().apply { emptyText.text = "ABC-1234-short-description" }
    private val suggestChip = Chip(AllIcons.Actions.Lightning) { chip -> suggest(chip) }.apply {
        text = "Suggest"
        chevron = false
        toolTipText = "Haiku names the branch from the message, reading the Jira issue it names"
    }
    private val projectChip = Chip(null) { chip -> chooseProject(chip) }
    private val branchChip = Chip(AllIcons.Vcs.Branch) { chip -> chooseBase(chip) }
    private val worktreeChip = Chip(AllIcons.Nodes.Folder) { chip -> chooseWorktree(chip) }
    private val planChip = Chip(PLAN_ICON) { update(choice.copy(plan = !choice.plan)) }.apply {
        text = "Plan"
        chevron = false
        toolTipText = "Start the session as the manager of a new plan, opened in a plan tab"
    }
    private val planName = JBTextField().apply { emptyText.text = "Name of the new plan" }
    private val send = SendButton("Start the session (Enter)") { start() }
    private val error = JBLabel().apply { foreground = UIUtil.getErrorForeground() }

    private val branchLabel = JBLabel("New branch").apply { foreground = UIUtil.getContextHelpForeground() }

    /** The new branch's name (or prefix in fan-out mode), a line of the bar of its own, shown only for a new branch. */
    private val nameRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 6, 4, 0)
        add(branchLabel, BorderLayout.WEST)
        add(branchName, BorderLayout.CENTER)
        // Centered at its own height: stretched to the field's, its text and hover background sat off the field's line.
        add(JPanel(GridBagLayout()).apply { isOpaque = false; add(suggestChip) }, BorderLayout.EAST)
    }

    /** The new plan's name, a line of the bar of its own, shown only with [planChip] on. */
    private val planRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 6, 4, 6)
        add(JBLabel("Plan name").apply { foreground = UIUtil.getContextHelpForeground() }, BorderLayout.WEST)
        add(planName, BorderLayout.CENTER)
    }

    /** The content height a popup holding the panel was last fitted to. */
    private var fittedHeight = -1

    init {
        isOpaque = false
        border = JBUI.Borders.empty(12)
        val card = Rounded(CARD, JBUI.scale(16), squareTop = false).apply {
            layout = BorderLayout(0, JBUI.scale(8))
            border = JBUI.Borders.empty(12, 14, 8, 10)
            add(JBScrollPane(prompt).apply { isOpaque = false; viewport.isOpaque = false; border = JBUI.Borders.empty() }, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(row(presetChip, variantsChip, modelChip, effortChip, profileChip, planChip), BorderLayout.WEST)
                add(send, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        val bar = Rounded(BAR, JBUI.scale(12), squareTop = true).apply {
            layout = BorderLayout()
            border = JBUI.Borders.empty(2, 6)
            // Read as a phrase: in the project, a new branch (or worktree, or the checkout) off that base.
            add(row(projectChip, step(), workspaceChip, step(), branchChip, worktreeChip), BorderLayout.NORTH)
            add(JPanel(VerticalLayout(0)).apply { isOpaque = false; add(nameRow); add(planRow) }, BorderLayout.SOUTH)
        }
        add(card)
        add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(0, 24); add(bar) })
        add(error)
        prompt.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode != KeyEvent.VK_ENTER) return
                e.consume()
                if (e.isShiftDown) prompt.replaceSelection("\n") else start()
            }
        })
        // On the text area itself, ahead of the IDE's paste, which takes only text from the clipboard.
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) {
                val mentions = pastedMentions(CopyPasteManager.getInstance().contents ?: return, PASTED_IMAGES) ?: return prompt.paste()
                prompt.replaceSelection(mentions.joinToString(" ", postfix = " "))
            }
        }.registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_PASTE).shortcutSet, prompt)
        prompt.text = continueOrigin?.initialPrompt ?: from?.let(::openingMessage) ?: draft?.text.orEmpty()
        prompt.caretPosition = prompt.text.length
        message = MessageDraft(prompt, kept = from != null || continueOrigin != null) { text ->
            storeDraft(text.takeIf { it.isNotBlank() }?.let { Draft(it, choice.toLast(), base) })
        }
        selectPreset(choice, draft?.base ?: choice.preset.base)
        ApplicationManager.getApplication().executeOnPooledThread { pruneImages(PASTED_IMAGES, Instant.now() - IMAGES_KEPT) }
    }

    /**
     * A fixed width, so the height changes only with the rows shown. The empty editor area centers the panel in a
     * `GridBagLayout`, which lays it out at its minimum size once the area is narrower than the preferred one; a
     * minimum below the preferred height squeezed the bar there, so the minimum is the preferred size.
     */
    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(720), super.getPreferredSize().height)

    override fun getMinimumSize(): Dimension = preferredSize

    private fun step() = JBLabel("›").apply { foreground = UIUtil.getContextHelpForeground() }

    private fun showError(text: String) {
        error.text = text
        error.isVisible = text.isNotEmpty()
        relayout()
    }

    /** A popup keeps the size it opened with, so it is fitted again whenever a row shows or hides. */
    private fun relayout() {
        revalidate()
        repaint()
        val height = preferredSize.height
        if (height == fittedHeight) return
        fittedHeight = height
        PopupUtil.getPopupContainerFor(this)?.pack(false, true)
    }

    /**
     * A configuration brings its own directory, whose repository is read again. [wanted] becomes the base while it is
     * among the branches read, else the one the base popup would preselect.
     */
    private fun selectPreset(new: Choice, wanted: String? = new.preset.base) {
        repo = null
        base = wanted
        update(new)
        repoReads.request(dirOf(new))
    }

    /** Another project's directory in place of the configuration's, whose repository is read again. */
    private fun selectProject(dir: String) {
        repo = null
        update(choice.copy(project = dir))
        repoReads.request(dirOf(choice))
    }

    /** Where a session of [choice] starts: the project chosen here, else the configuration's directory. */
    private fun dirOf(choice: Choice): Path = choice.project?.let(Path::of) ?: choice.preset.dir(projectBase(project))

    private fun update(new: Choice) {
        choice = new
        presetChip.text = new.preset.name
        val hasVariants = new.preset.variants.size >= 2 && continueOrigin == null
        if (hasVariants && selectedVariants.none { it in new.preset.variants }) {
            selectedVariants.clear()
            selectedVariants.addAll(new.preset.variants)
        } else if (hasVariants) {
            selectedVariants.retainAll(new.preset.variants.toSet())
        }
        val activeFanOut = new.fanOut && hasVariants
        variantsChip.isVisible = hasVariants
        variantsChip.selected = activeFanOut
        if (hasVariants) {
            val total = new.preset.variants.size
            val picked = selectedVariants.size
            variantsChip.text = when {
                !activeFanOut -> "1 variant"
                picked == total -> "All $total variants"
                else -> "$picked of $total variants"
            }
            variantsChip.toolTipText = if (activeFanOut) {
                "Run $picked selected variants in parallel worktrees off the same base"
            } else {
                "Click to run all $total variants in parallel worktrees or choose a subset"
            }
        }
        modelChip.isVisible = !activeFanOut
        effortChip.isVisible = !activeFanOut
        modelChip.text = modelLabel(new.model)
        effortChip.text = new.effort.replaceFirstChar(Char::uppercase)
        profileChip.text = profileLabel(new.profile)
        workspaceChip.icon = if (new.worktree) AllIcons.Actions.NewFolder else AllIcons.Nodes.Folder
        workspaceChip.text = Workspace.of(new).text
        branchLabel.text = if (activeFanOut) "Branch prefix" else "New branch"
        nameRow.isVisible = new.newBranch
        planChip.isEnabled = !activeFanOut
        planChip.selected = new.plan
        planChip.toolTipText = if (activeFanOut) {
            "Cannot bind multiple parallel variants to one plan manager"
        } else {
            "Start the session as the manager of a new plan, opened in a plan tab"
        }
        planRow.isVisible = new.plan
        send.toolTipText = if (activeFanOut) {
            "Start ${selectedVariants.size} variant sessions in parallel worktrees (Enter)"
        } else {
            "Start the session (Enter)"
        }
        val found = repo?.getOrNull()
        // In the checkout the branch is only shown; a worktree is made off the base picked here.
        branchChip.text = when {
            repo == null -> "Reading branches..."
            found == null -> "No repository"
            new.worktree -> base!!
            else -> found.current
        }
        branchChip.chevron = new.worktree && found != null
        branchChip.isVisible = !new.existing
        worktreeChip.isVisible = new.existing
        worktreeChip.text = when {
            repo == null -> "Reading worktrees..."
            found == null -> "No repository"
            else -> existingDir?.let(::dirName) ?: "No worktrees"
        }
        worktreeChip.chevron = found?.worktrees?.isNotEmpty() == true
        val dir = dirOf(new)
        projectChip.text = dirName(dir)
        projectChip.icon = projectIcon(dir, dirName(dir), 16)
        workspaceChip.isEnabled = found != null
        showError(listOfNotNull(
            repo?.exceptionOrNull()?.message?.takeIf { new.worktree || new.existing },
            read.exceptionOrNull()?.let { "Broken ${PresetStore.INSTANCE.file}: ${it.message}" },
        ).joinToString("\n"))
        // With no message, another panel's draft stays: the empty editor area keeps its panel while a popup is used.
        if (prompt.text.isNotBlank()) message.flush()
    }

    private fun choicesOf(repo: Repo) = baseChoices(repo.git.branches, repo.git.default, recentBases(repo.git.mainRoot))

    /** The list is read off the EDT: a recent project on a drive gone offline would stall it on the existence check. */
    private fun chooseProject(chip: Chip) {
        val own = choice.preset.project
        val open = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath }
        val recent = RecentProjectsManagerBase.getInstanceEx().getRecentPaths()
        val modality = ModalityState.stateForComponent(this)
        ApplicationManager.getApplication().executeOnPooledThread {
            val items = projectChoices(own, open, recent) { Path.of(it).isDirectory() }
            ApplicationManager.getApplication().invokeLater({
                if (!chip.isShowing) return@invokeLater
                choose(chip, items, items.firstOrNull { Path.of(it) == dirOf(choice) }, { dirName(Path.of(it)) }, { it }, search = true) {
                    selectProject(it)
                }
            }, modality)
        }
    }

    private fun chooseVariants(chip: Chip) {
        val all = choice.preset.variants
        if (all.size < 2) return
        lateinit var popup: JBPopup
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(8, 10)
        }
        val checks = LinkedHashMap<Variant, JBCheckBox>()
        fun applySelection() {
            val picked = all.filter { checks[it]?.isSelected == true }
            when {
                picked.size >= 2 -> {
                    selectedVariants.clear()
                    selectedVariants.addAll(picked)
                    update(choice.withFanOut(true))
                }
                picked.size == 1 -> {
                    val single = picked.single()
                    selectedVariants.clear()
                    selectedVariants.addAll(all)
                    update(choice.withFanOut(false).copy(model = single.model ?: DEFAULT_MODEL, effort = single.effort ?: DEFAULT_EFFORT))
                }
                else -> {
                    update(choice.withFanOut(false))
                }
            }
        }
        val quick = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
            isOpaque = false
            alignmentX = 0f
            add(ActionLink("All (${all.size})") {
                checks.values.forEach { it.isSelected = true }
                applySelection()
            })
            add(ActionLink("Single") {
                update(choice.withFanOut(false))
                popup.cancel()
            })
        }
        panel.add(quick)
        for (v in all) {
            val checked = choice.fanOut && v in selectedVariants
            val cb = JBCheckBox(variantLabel(v), checked).apply {
                isOpaque = false
                alignmentX = 0f
                addActionListener { applySelection() }
            }
            checks[v] = cb
            panel.add(cb)
        }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, null)
            .setTitle("Run Variants")
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .createPopup()
        popup.show(RelativePoint(chip, Point(0, chip.height)))
    }

    private fun chooseBase(chip: Chip) {
        val found = repo?.getOrNull() ?: return
        if (!choice.worktree) return
        val recent = recentBases(found.git.mainRoot)
        choose(chip, choicesOf(found).items, base, { it }, { branchTag(it, found.current, found.git.default, recent) }, search = true) {
            base = it
            update(choice)
        }
    }

    private fun chooseWorktree(chip: Chip) {
        val found = repo?.getOrNull()?.takeIf { it.worktrees.isNotEmpty() } ?: return
        choose(chip, found.worktrees, found.worktrees.firstOrNull { it.path == existingDir }, { dirName(it.path) }, { it.branch }, search = true) {
            existingDir = it.path
            update(choice)
        }
    }

    /** Haiku's name for the branch, from the message; the message may be no more than a Jira key. */
    private fun suggest(chip: Chip) {
        chip.isEnabled = false
        chip.text = "Naming..."
        suggestInBackground(chip, dirOf(choice), prompt.text) { result ->
            chip.isEnabled = true
            chip.text = "Suggest"
            result.onSuccess { branchName.text = it }
            showError(result.exceptionOrNull()?.message.orEmpty())
        }
    }

    private fun start() {
        val branch = branchName.text.trim().takeIf { choice.newBranch }
        if (branch?.isEmpty() == true) return showError("Name the new branch, or let Suggest name it from the message")
        val plan = planName.text.trim().takeIf { choice.plan }
        if (plan?.isEmpty() == true) return showError("Name the new plan")
        if (choice.existing && existingDir == null) {
            return showError(if (repo == null) "The worktrees are still being read" else "The project has no worktree to start in")
        }
        val start = choice.toPreset(base, existingDir.takeIf { choice.existing })
        val missing = start.missingDirs(start.dir(projectBase(project)))
        if (missing.isNotEmpty()) {
            // Before anything is stored or cleared, so the message stays to be started elsewhere.
            return showError("No longer exists: ${missing.joinToString()}; choose another project")
        }
        val text = prompt.text.trim().ifEmpty { null }
        if (choice.fanOut && choice.preset.variants.size >= 2 && continueOrigin == null) {
            val ordered = choice.preset.variants.filter { it in selectedVariants }
            if (ordered.size < 2) return showError("Select at least 2 variants to run in parallel")
            if (repo == null) return showError("The repository branches are still being read")
            if (repo?.isFailure == true) return showError(repo?.exceptionOrNull()?.message ?: "No git repository")
            saveChoice(LAST, choice.toLast())
            val where = RelativePoint.fromScreen(RelativePoint(send, Point(0, send.height)).screenPoint)
            message.set("")
            planName.text = ""
            started()
            val fanOutPreset = choice.preset.copy(profile = choice.profile.takeIf { it != DEFAULT_PROFILE })
            startVariantFanOut(
                project = project,
                preset = fanOutPreset,
                variants = ordered,
                where = where,
                prompt = text,
                branchPrefix = branch,
                baseOverride = base,
                dirOverride = dirOf(choice),
            )
            return
        }
        if (continueOrigin == null) saveChoice(LAST, choice.toLast())
        // Taken from the screen: [started] may close the popup holding the button, and the base popup of a worktree
        // started before its branches are read opens here.
        val where = RelativePoint.fromScreen(RelativePoint(send, Point(0, send.height)).screenPoint)
        message.set("")
        planName.text = ""
        started()
        val sameProject = continueOrigin != null && dirOf(choice).normalize() == continueOrigin.sessionProject.normalize()
        startPreset(
            project = project,
            preset = start,
            where = where,
            prompt = text,
            branch = branch,
            planName = plan,
            sessionProject = if (sameProject) continueOrigin.sessionProject else null,
            folderId = if (sameProject) continueOrigin.folderId else null,
            planStart = if (sameProject) continueOrigin.planStart else null,
        )
    }
}

private fun loadChoice(key: String) = PropertiesComponent.getInstance().run {
    LastChoice(
        getValue("$key.preset"), getValue("$key.model"), getValue("$key.effort"), getValue("$key.worktree")?.toBooleanStrict(),
        getValue("$key.newBranch")?.toBooleanStrict(), getValue("$key.project"), getValue("$key.existing")?.toBooleanStrict(),
        getValue("$key.plan")?.toBooleanStrict(), getValue("$key.profile"), getValue("$key.fanOut")?.toBooleanStrict(),
    ).present { Path.of(it).isDirectory() }
}

/** Null removes the stored choices. */
private fun saveChoice(key: String, choice: LastChoice?) = PropertiesComponent.getInstance().run {
    setValue("$key.preset", choice?.preset)
    setValue("$key.model", choice?.model)
    setValue("$key.effort", choice?.effort)
    setValue("$key.worktree", choice?.worktree?.toString())
    setValue("$key.newBranch", choice?.newBranch?.toString())
    setValue("$key.project", choice?.project)
    setValue("$key.existing", choice?.existing?.toString())
    setValue("$key.plan", choice?.plan?.toString())
    setValue("$key.profile", choice?.profile)
    setValue("$key.fanOut", choice?.fanOut?.toString())
}

private fun loadDraft(): Draft? {
    val properties = PropertiesComponent.getInstance()
    val text = properties.getValue("$LAST.draft.text") ?: return null
    return Draft(text, loadChoice("$LAST.draft"), properties.getValue("$LAST.draft.base"))
}

/** Null removes the stored draft. */
private fun storeDraft(draft: Draft?) {
    PropertiesComponent.getInstance().setValue("$LAST.draft.text", draft?.text)
    PropertiesComponent.getInstance().setValue("$LAST.draft.base", draft?.base)
    saveChoice("$LAST.draft", draft?.choice)
}

/** The panel in place of an empty editor area; Air shows its own composer there too unless `air.inline.empty.state.prompt` is off. */
class PromptEmptyState : EditorEmptyStateComponentProvider {
    override fun isAvailable(splitters: EditorsSplitters) = splitters.manager.project.basePath != null
    override suspend fun createComponent(splitters: EditorsSplitters): JComponent =
        buildEditorEmptyStateComponentOnUiThread { PromptPanel(splitters.manager.project, {}) }
    override fun claimsFocus(splitters: EditorsSplitters) = true
    override fun getPreferredFocusedComponent(component: JComponent) = (component as PromptPanel).prompt
}

/** The same panel in a popup, wherever the editor area is. */
class NewSessionWithPromptAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.basePath != null
    }
    override fun actionPerformed(e: AnActionEvent) = showPromptPopup(e.project!!)
}

/** The panel in a popup centered in [project]'s window, opened [from] a configuration when given; [fanOut] pre-enables all-variants mode. */
fun showPromptPopup(project: Project, from: Preset? = null, fanOut: Boolean = false) {
    lateinit var popup: JBPopup
    val panel = PromptPanel(project, { popup.cancel() }, from, initialFanOut = fanOut)
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, panel.prompt)
        .setRequestFocus(true).setResizable(true).setMovable(true).setCancelOnClickOutside(true)
        .createPopup()
    popup.showCenteredInCurrentWindow(project)
}

/** The composer popup prefilled with a distilled continuation handoff from [origin]. */
fun showContinuePopup(project: Project, from: Preset, origin: ContinueOrigin) {
    lateinit var popup: JBPopup
    val panel = PromptPanel(project, { popup.cancel() }, from, origin)
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, panel.prompt)
        .setRequestFocus(true).setResizable(true).setMovable(true).setCancelOnClickOutside(true)
        .createPopup()
    popup.showCenteredInCurrentWindow(project)
}

fun profileLabel(name: String) = if (name == DEFAULT_PROFILE) "Default" else name
