package dev.myair.reviewview

import dev.myair.editor.REVIEW_ICON
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.util.ui.JBUI
import dev.myair.MyAirSettings
import dev.myair.actions.Git
import dev.myair.actions.MODELS
import dev.myair.actions.background
import dev.myair.actions.parseBranches
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.projectBase
import dev.myair.review.buildQuickReviewPreflight
import dev.myair.review.quickReviewClaudeArgs
import dev.myair.review.quickReviewTabTitle
import dev.myair.store.EFFORTS
import dev.myair.store.Homes
import dev.myair.store.Profile
import dev.myair.store.QuickReviewConfig
import dev.myair.store.QuickReviewConfigStore
import dev.myair.store.QuickReviewer
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.nio.file.Path
import java.util.UUID
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

/**
 * Starts a lightweight Quick Review session for [branch] against [baseOverride] (or its stored/default base)
 * without creating a review folder. Runs git worktree resolution and SemanticDiff pre-flight off-EDT, then opens
 * one conductor session tab that delegates to its configured background reviewer subagents. EDT.
 */
fun startQuickReview(
    project: Project,
    branch: String,
    dirHint: Path,
    baseOverride: String?,
    pr: Int?,
    context: String?,
    config: QuickReviewConfig,
    profile: Profile,
) {
    ThreadingAssertions.assertEventDispatchThread()
    val worktreesSetting = MyAirSettings.getInstance().worktreesDir
    background(project, "Preparing Quick Review of $branch", {
        val worktree = reviewWorkTree(dirHint, branch, worktreesSetting)
        val base = baseOverride?.trim()?.ifEmpty { null } ?: Git.baseOf(worktree)
        val main = Git.mainCheckout(worktree)
        val preflight = buildQuickReviewPreflight(worktree, branch, base, pr, context, config.filterNoise)
        val args = quickReviewClaudeArgs(
            config = config,
            preflight = preflight,
            promptDir = Homes.myAir.resolve("prompts"),
        )
        Triple(worktree, main, args)
    }) { (worktree, main, args) ->
        ClaudeSessionOpener.startNew(
            project = project,
            sessionProject = main,
            cwd = worktree,
            id = UUID.randomUUID().toString(),
            args = args,
            profile = profile,
            title = quickReviewTabTitle(branch, pr),
        )
    }
}

/** Opens the Quick Review dialog for [dirHint], preselecting [initialBranch] and [initialBase]. EDT. */
fun openQuickReviewDialog(
    project: Project,
    dirHint: Path,
    initialBranch: String? = null,
    initialBase: String? = null,
) {
    ThreadingAssertions.assertEventDispatchThread()
    background(project, "Reading branches for Quick Review", {
        val mainRoot = Git.mainRoot(dirHint)
        val branches = parseBranches(Git.run(mainRoot, "for-each-ref", "--sort=-committerdate", "--format=%(refname)", "refs/heads"))
        val current = initialBranch ?: Git.headBranch(dirHint) ?: branches.firstOrNull().orEmpty()
        val base = initialBase ?: runCatching { Git.baseOf(dirHint) }.getOrNull().orEmpty()
        val config = QuickReviewConfigStore.INSTANCE.read().getOrElse { QuickReviewConfig() }
        Quad(branches, current, base, config)
    }) { (branches, current, base, config) ->
        if (branches.isEmpty()) {
            Messages.showErrorDialog(project, "$dirHint has no local branches.", "Quick Review")
            return@background
        }
        val dialog = QuickReviewDialog(project, branches, current, base, config)
        if (!dialog.showAndGet()) return@background
        val updatedConfig = dialog.resultConfig()
        runCatching { QuickReviewConfigStore.INSTANCE.write(updatedConfig) }
        val profile = chooseProfile(project, "Quick Review", "Profile the Quick Review conductor runs in:") ?: return@background
        startQuickReview(
            project = project,
            branch = dialog.selectedBranch(),
            dirHint = dirHint,
            baseOverride = dialog.selectedBase(),
            pr = dialog.selectedPr(),
            context = dialog.selectedContext(),
            config = updatedConfig,
            profile = profile,
        )
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

/** Tools menu action to launch a Quick Review on any local branch of the current project. */
class QuickReviewAction : DumbAwareAction(
    "Quick Review Branch...",
    "Start a lightweight conductor session with hidden background reviewer subagents",
    REVIEW_ICON,
) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.basePath != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        openQuickReviewDialog(project, projectBase(project))
    }
}

/** Dialog to pick branch/base/context and configure the conductor + background reviewer subagents. */
class QuickReviewDialog(
    project: Project,
    branches: List<String>,
    initialBranch: String,
    initialBase: String,
    private val initialConfig: QuickReviewConfig,
) : DialogWrapper(project) {
    private val branchCombo = ComboBox(branches.toTypedArray()).apply {
        isEditable = true
        selectedItem = initialBranch.ifEmpty { branches.firstOrNull().orEmpty() }
    }
    private val baseField = JBTextField(initialBase)
    private val prField = JBTextField()
    private val contextField = JBTextField()
    private val modelCombo = ComboBox((listOf("") + MODELS).toTypedArray()).apply {
        isEditable = true
        selectedItem = initialConfig.model.orEmpty()
    }
    private val effortCombo = ComboBox((listOf("") + EFFORTS).toTypedArray()).apply {
        selectedItem = initialConfig.effort.orEmpty()
    }
    private val preventionCheck = JBCheckBox("Propose deterministic prevention rules", initialConfig.includePrevention)
    private val filterNoiseCheck = JBCheckBox("Filter noise files (lockfiles, generated)", initialConfig.filterNoise)

    private val reviewerRows = mutableListOf<ReviewerRow>()
    private val reviewersContainer = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
    }

    init {
        title = "Quick Review"
        setOKButtonText("Start Quick Review")
        initialConfig.reviewers.forEach { addReviewerRow(it) }
        init()
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, 10)).apply {
            preferredSize = Dimension(700, 560)
        }

        val form = JPanel(GridBagLayout())
        var row = 0
        fun addRow(label: String, comp: JComponent) {
            form.add(
                JLabel(label),
                GridBagConstraints().apply {
                    gridx = 0; gridy = row; anchor = GridBagConstraints.WEST
                    insets = JBUI.insets(3, 0, 3, 8)
                },
            )
            form.add(
                comp,
                GridBagConstraints().apply {
                    gridx = 1; gridy = row; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL
                    insets = JBUI.insets(3, 0)
                },
            )
            row++
        }

        addRow("Branch:", branchCombo)
        addRow("Base (blank = auto):", baseField)
        addRow("PR # (optional):", prField)
        addRow("PR goal / context:", contextField)

        val conductorRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            add(JLabel("Model:"))
            add(modelCombo)
            add(JLabel("Effort:"))
            add(effortCombo)
        }
        addRow("Conductor session:", conductorRow)

        val optionsRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            add(preventionCheck)
            add(filterNoiseCheck)
        }
        addRow("Options:", optionsRow)

        val subHeader = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.emptyTop(6)
            add(JLabel("Background reviewer subagents (hidden from session tree):"), BorderLayout.WEST)
            add(
                JButton("+ Add Reviewer").apply {
                    addActionListener {
                        addReviewerRow(
                            QuickReviewer(
                                name = "Custom Reviewer ${reviewerRows.size + 1}",
                                description = "Focused review role",
                                prompt = "Review the diff for concrete issues with file:line and failure scenarios.",
                                model = "sonnet",
                                effort = "medium",
                            ),
                        )
                    }
                },
                BorderLayout.EAST,
            )
        }

        val scroll = JBScrollPane(
            reviewersContainer,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
        )

        val top = JPanel(BorderLayout()).apply {
            add(form, BorderLayout.CENTER)
            add(subHeader, BorderLayout.SOUTH)
        }
        root.add(top, BorderLayout.NORTH)
        root.add(scroll, BorderLayout.CENTER)
        return root
    }

    private fun addReviewerRow(reviewer: QuickReviewer) {
        val enabledCheck = JBCheckBox("", reviewer.enabled)
        val nameField = JBTextField(reviewer.name, 18)
        val descField = JBTextField(reviewer.description)
        val modelBox = ComboBox((listOf("") + MODELS).toTypedArray()).apply {
            isEditable = true
            selectedItem = reviewer.model.orEmpty()
        }
        val effortBox = ComboBox((listOf("") + EFFORTS).toTypedArray()).apply {
            selectedItem = reviewer.effort.orEmpty()
        }
        val promptArea = JBTextArea(reviewer.prompt, 3, 40).apply {
            lineWrap = true
            wrapStyleWord = true
        }

        val card = JPanel(BorderLayout(0, 4)).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground(), 1),
                JBUI.Borders.empty(6),
            )
            maximumSize = Dimension(Int.MAX_VALUE, 175)
        }
        val rowEntry = ReviewerRow(enabledCheck, nameField, descField, modelBox, effortBox, promptArea, card)
        reviewerRows += rowEntry

        val removeBtn = JButton("Remove").apply {
            addActionListener {
                if (reviewerRows.size <= 1) return@addActionListener
                reviewerRows.remove(rowEntry)
                rebuildReviewers()
            }
        }
        val head = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(enabledCheck)
            add(nameField)
            add(JLabel("Model:"))
            add(modelBox)
            add(JLabel("Effort:"))
            add(effortBox)
            add(removeBtn)
        }
        val body = JPanel(BorderLayout(0, 4)).apply {
            add(descField, BorderLayout.NORTH)
            add(JBScrollPane(promptArea), BorderLayout.CENTER)
        }
        card.add(head, BorderLayout.NORTH)
        card.add(body, BorderLayout.CENTER)
        rebuildReviewers()
    }

    private fun rebuildReviewers() {
        reviewersContainer.removeAll()
        for (entry in reviewerRows) {
            reviewersContainer.add(entry.card)
            reviewersContainer.add(Box.createVerticalStrut(6))
        }
        reviewersContainer.revalidate()
        reviewersContainer.repaint()
    }

    override fun doValidate(): ValidationInfo? {
        if (selectedBranch().isBlank()) return ValidationInfo("Branch cannot be blank.", branchCombo)
        val prRaw = prField.text.trim()
        if (prRaw.isNotEmpty() && runCatching { prNumber(prRaw) }.isFailure) {
            return ValidationInfo("PR must be a positive integer.", prField)
        }
        val built = runCatching { resultConfig() }.getOrElse {
            return ValidationInfo(it.message ?: "Invalid reviewer configuration.")
        }
        if (built.reviewers.none { it.enabled }) {
            return ValidationInfo("Enable at least one background reviewer subagent.")
        }
        return null
    }

    fun selectedBranch(): String = (branchCombo.editor?.item?.toString() ?: branchCombo.selectedItem?.toString()).orEmpty().trim()
    fun selectedBase(): String? = baseField.text.trim().ifEmpty { null }
    fun selectedPr(): Int? = prNumber(prField.text)
    fun selectedContext(): String? = contextField.text.trim().ifEmpty { null }

    fun resultConfig(): QuickReviewConfig {
        val mainModel = (modelCombo.editor?.item?.toString() ?: modelCombo.selectedItem?.toString()).orEmpty().trim().ifEmpty { null }
        val mainEffort = effortCombo.selectedItem?.toString().orEmpty().trim().ifEmpty { null }
        val reviewers = reviewerRows.map { r ->
            QuickReviewer(
                name = r.name.text.trim(),
                description = r.description.text.trim(),
                prompt = r.prompt.text.trim(),
                model = (r.model.editor?.item?.toString() ?: r.model.selectedItem?.toString()).orEmpty().trim().ifEmpty { null },
                effort = r.effort.selectedItem?.toString().orEmpty().trim().ifEmpty { null },
                enabled = r.enabled.isSelected,
            )
        }
        return QuickReviewConfig(
            model = mainModel,
            effort = mainEffort,
            reviewers = reviewers,
            includePrevention = preventionCheck.isSelected,
            filterNoise = filterNoiseCheck.isSelected,
        )
    }

    private data class ReviewerRow(
        val enabled: JBCheckBox,
        val name: JBTextField,
        val description: JBTextField,
        val model: ComboBox<String>,
        val effort: ComboBox<String>,
        val prompt: JBTextArea,
        val card: JPanel,
    )
}
