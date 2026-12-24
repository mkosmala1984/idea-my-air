package dev.myair.prompt

import dev.myair.editor.REVIEW_ICON
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.actions.Git
import dev.myair.actions.GitRepo
import dev.myair.actions.JiraCategory
import dev.myair.actions.JiraPreparedContext
import dev.myair.actions.JiraTicketAnalysis
import dev.myair.actions.JiraWorktreePlan
import dev.myair.actions.MODELS
import dev.myair.actions.baseChoices
import dev.myair.actions.clipboardJiraInput
import dev.myair.actions.extractJiraKey
import dev.myair.actions.recentBases
import dev.myair.editor.CLAUDE_ICON
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.EFFORTS
import dev.myair.store.ProfileStore
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.nio.file.Path
import javax.swing.JPanel

private const val JIRA_PREF_PREFIX = "dev.myair.jira."
private const val AUTO_BASE_LABEL = "Auto (Haiku)"

/** User selections submitted from [StartFromJiraPanel]. */
data class JiraStartRequest(
    val input: String,
    val model: String,
    val effort: String,
    val profile: String,
    val baseBranchOverride: String?,
    val reviewBeforeStart: Boolean,
)

/** Confirmed plan returned from [JiraReviewPanel] after Haiku's analysis. */
data class JiraConfirmedPlan(
    val plan: JiraWorktreePlan,
    val analysis: JiraTicketAnalysis,
)

/**
 * Composer-styled popup for entering a Jira ticket URL or key and choosing model, effort, profile, base branch
 * (`Auto (Haiku)` or a specific branch), and whether to review Haiku's decision before starting.
 */
private class StartFromJiraPanel(
    private val dir: Path,
    initialInput: String,
    private val submitted: (JiraStartRequest) -> Unit,
) : JPanel(VerticalLayout(0)) {
    private val props = PropertiesComponent.getInstance()
    private var model: String = props.getValue("${JIRA_PREF_PREFIX}model", DEFAULT_MODEL)
    private var effort: String = props.getValue("${JIRA_PREF_PREFIX}effort", DEFAULT_EFFORT).takeIf { it in EFFORTS } ?: DEFAULT_EFFORT
    private var profile: String = props.getValue("${JIRA_PREF_PREFIX}profile", DEFAULT_PROFILE)
    private var reviewBeforeStart: Boolean = props.getBoolean("${JIRA_PREF_PREFIX}review", true)
    private var baseOverride: String? = null
    private var loadedRepo: GitRepo? = null

    val inputField = JBTextField(initialInput).apply {
        font = JBUI.Fonts.label().biggerOn(1f)
        isOpaque = false
        border = JBUI.Borders.empty()
        emptyText.text = "Paste Jira ticket URL or key (e.g. https://.../browse/ABC-1234)"
    }
    private val modelChip = Chip(CLAUDE_ICON) { pickModel() }
    private val effortChip = Chip(AllIcons.Actions.Lightning) { pickEffort() }
    private val profileChip = Chip(AllIcons.General.User) { pickProfile() }
    private val reviewChip = Chip(REVIEW_ICON) {
        reviewBeforeStart = !reviewBeforeStart
        props.setValue("${JIRA_PREF_PREFIX}review", reviewBeforeStart, true)
        renderChips()
    }.apply {
        chevron = false
        toolTipText = "Show Haiku's chosen branch, base branch, and ticket type for confirmation before starting"
    }
    private val baseChip = Chip(AllIcons.Vcs.Branch) { pickBase() }.apply {
        toolTipText = "Leave on Auto (Haiku) to pick the base branch from Fix Version rules, or choose a branch explicitly"
    }
    private val send = SendButton("Analyze Jira ticket and start session (Enter)") { submit() }
    private val error = JBLabel().apply { foreground = UIUtil.getErrorForeground(); isVisible = false; border = JBUI.Borders.empty(4, 14, 0, 14) }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(12)
        val profiles = ProfileStore.getInstance().all()
        if (profiles.none { it.name == profile }) profile = DEFAULT_PROFILE
        profileChip.isVisible = profiles.size > 1

        val card = Rounded(CARD, JBUI.scale(16), squareTop = false).apply {
            layout = BorderLayout(0, JBUI.scale(10))
            border = JBUI.Borders.empty(12, 14, 8, 10)
            add(inputField, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(row(modelChip, effortChip, profileChip, reviewChip), BorderLayout.WEST)
                add(send, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        val bar = Rounded(BAR, JBUI.scale(12), squareTop = true).apply {
            layout = BorderLayout(JBUI.scale(6), 0)
            border = JBUI.Borders.empty(4, 10)
            add(baseChip, BorderLayout.WEST)
            add(JBLabel("Haiku reads the ticket via Jira MCP tools").apply {
                foreground = UIUtil.getContextHelpForeground()
            }, BorderLayout.EAST)
        }
        add(card)
        add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(0, 24); add(bar) })
        add(error)

        inputField.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    e.consume()
                    submit()
                }
            }
        })
        renderChips()
        loadRepoInBackground()
    }

    override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { width = maxOf(width, JBUI.scale(720)) }

    private fun renderChips() {
        modelChip.text = modelLabel(model)
        effortChip.text = effort.replaceFirstChar(Char::uppercase)
        profileChip.text = profile
        reviewChip.text = "Review"
        reviewChip.selected = reviewBeforeStart
        baseChip.text = "Base: ${baseOverride ?: AUTO_BASE_LABEL}"
    }

    private fun loadRepoInBackground() {
        val modality = ModalityState.stateForComponent(this)
        ApplicationManager.getApplication().executeOnPooledThread {
            val repo = runCatching { Git.repo(dir) }.getOrNull()
            ApplicationManager.getApplication().invokeLater({ loadedRepo = repo }, modality)
        }
    }

    private fun pickModel() {
        choose(modelChip, MODELS, model, ::modelLabel, title = "Model") {
            model = it
            props.setValue("${JIRA_PREF_PREFIX}model", model)
            renderChips()
        }
    }

    private fun pickEffort() {
        choose(effortChip, EFFORTS, effort, { it.replaceFirstChar(Char::uppercase) }, title = "Effort") {
            effort = it
            props.setValue("${JIRA_PREF_PREFIX}effort", effort)
            renderChips()
        }
    }

    private fun pickProfile() {
        val names = ProfileStore.getInstance().all().map { it.name }
        choose(profileChip, names, profile, { it }, title = "Claude Profile") {
            profile = it
            props.setValue("${JIRA_PREF_PREFIX}profile", profile)
            renderChips()
        }
    }

    private fun pickBase() {
        val repo = loadedRepo ?: return
        val choices = baseChoices(repo.branches, repo.default, recentBases(repo.mainRoot))
        val items = listOf(AUTO_BASE_LABEL) + choices.items
        val recent = recentBases(repo.mainRoot)
        choose(
            baseChip,
            items,
            baseOverride ?: AUTO_BASE_LABEL,
            { it },
            tag = { item -> if (item == AUTO_BASE_LABEL) "from Fix Version" else branchTag(item, null, repo.default, recent) },
            title = "Base Branch",
            search = true,
        ) {
            baseOverride = it.takeIf { it != AUTO_BASE_LABEL }
            renderChips()
        }
    }

    private fun submit() {
        val text = inputField.text.trim()
        if (text.isEmpty() || extractJiraKey(text) == null) {
            error.text = "Enter a Jira ticket URL or key (e.g. ABC-1234)"
            error.isVisible = true
            revalidate()
            repaint()
            return
        }
        submitted(JiraStartRequest(text, model, effort, profile, baseOverride, reviewBeforeStart))
    }
}

/**
 * Confirmation popup shown after Haiku analyzes a Jira ticket (when Review mode is enabled): lets the user inspect or
 * adjust the category (`Bug` / `Feature` / `Task`), base branch, and new branch name before running git and launching.
 */
private class JiraReviewPanel(
    private val context: JiraPreparedContext,
    private val request: JiraStartRequest,
    private val confirmed: (JiraConfirmedPlan) -> Unit,
) : JPanel(VerticalLayout(0)) {
    private var category: JiraCategory = context.analysis.category
    private var baseBranch: String = when (val p = context.plan) {
        is JiraWorktreePlan.CreateBranch -> p.baseBranch
        is JiraWorktreePlan.AttachBranch -> p.baseBranch
        is JiraWorktreePlan.ReuseWorktree -> context.resolvedBase
    }

    val branchField = JBTextField(context.plan.branchName).apply {
        isOpaque = false
        border = JBUI.Borders.empty()
        isEditable = context.plan is JiraWorktreePlan.CreateBranch
    }
    private val categoryChip = Chip(AllIcons.Actions.Edit) { pickCategory() }
    private val baseChip = Chip(AllIcons.Vcs.Branch) { pickBase() }.apply {
        isEnabled = context.plan !is JiraWorktreePlan.ReuseWorktree
    }
    private val send = SendButton("Prepare worktree & start session (Enter)") { confirm() }
    private val error = JBLabel().apply { foreground = UIUtil.getErrorForeground(); isVisible = false; border = JBUI.Borders.empty(4, 14, 0, 14) }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(12)
        val a = context.analysis
        val headerText = buildString {
            append("${a.issueKey}")
            if (a.summary.isNotBlank()) append(" — ${a.summary}")
        }
        val metaParts = buildList {
            add("Type: ${a.issueType}")
            if (a.fixVersions.isNotEmpty()) add("Fix versions: ${a.fixVersions.joinToString(", ")}")
            a.baseBranchReason?.let { add(it) }
        }
        val workspaceAction = when (val p = context.plan) {
            is JiraWorktreePlan.ReuseWorktree -> "Reuse existing worktree (${p.match.worktree?.path}) + git pull --ff-only"
            is JiraWorktreePlan.AttachBranch -> "Attach new worktree to existing branch (${p.match.ref}) + pull"
            is JiraWorktreePlan.CreateBranch -> "Create new branch & worktree"
        }

        val info = JPanel(VerticalLayout(JBUI.scale(4))).apply {
            isOpaque = false
            add(JBLabel(headerText).apply { font = JBUI.Fonts.label().asBold().biggerOn(1f) })
            if (metaParts.isNotEmpty()) {
                add(JBLabel(metaParts.joinToString("  ·  ")).apply { foreground = UIUtil.getContextHelpForeground() })
            }
            add(JBLabel(workspaceAction).apply { foreground = UIUtil.getContextHelpForeground() })
        }

        val card = Rounded(CARD, JBUI.scale(16), squareTop = false).apply {
            layout = BorderLayout(0, JBUI.scale(10))
            border = JBUI.Borders.empty(12, 14, 8, 10)
            add(info, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(row(
                    categoryChip,
                    baseChip,
                    JBLabel("  ${modelLabel(request.model)} · ${request.effort.replaceFirstChar(Char::uppercase)}").apply {
                        foreground = UIUtil.getContextHelpForeground()
                    },
                ), BorderLayout.WEST)
                add(send, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        val bar = Rounded(BAR, JBUI.scale(12), squareTop = true).apply {
            layout = BorderLayout(JBUI.scale(6), 0)
            border = JBUI.Borders.empty(6, 12)
            add(JBLabel(AllIcons.Vcs.Branch), BorderLayout.WEST)
            add(branchField, BorderLayout.CENTER)
        }
        add(card)
        add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(0, 24); add(bar) })
        add(error)

        branchField.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    e.consume()
                    confirm()
                }
            }
        })
        renderChips()
    }

    override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { width = maxOf(width, JBUI.scale(720)) }

    private fun renderChips() {
        categoryChip.text = "Mode: ${category.label}"
        baseChip.text = "Base: $baseBranch"
    }

    private fun pickCategory() {
        choose(
            categoryChip,
            JiraCategory.entries,
            category,
            { it.label },
            tag = {
                when (it) {
                    JiraCategory.BUG -> "analyze & fix"
                    JiraCategory.FEATURE -> "verify assumptions"
                    JiraCategory.TASK -> "analyze & plan"
                }
            },
            title = "Session Mode",
        ) {
            category = it
            renderChips()
        }
    }

    private fun pickBase() {
        val repo = context.repo
        val recent = recentBases(repo.mainRoot)
        val choices = baseChoices(repo.branches, repo.default, recent)
        choose(
            baseChip,
            choices.items,
            baseBranch,
            { it },
            tag = { branchTag(it, null, repo.default, recent) },
            title = "Base Branch",
            search = true,
        ) {
            baseBranch = it
            renderChips()
        }
    }

    private fun confirm() {
        val finalPlan = when (val p = context.plan) {
            is JiraWorktreePlan.ReuseWorktree -> p
            is JiraWorktreePlan.AttachBranch -> p.copy(baseBranch = baseBranch)
            is JiraWorktreePlan.CreateBranch -> {
                val name = branchField.text.trim()
                if (name.isEmpty()) {
                    error.text = "Branch name cannot be empty"
                    error.isVisible = true
                    revalidate()
                    repaint()
                    return
                }
                p.copy(branchName = name, baseBranch = baseBranch)
            }
        }
        confirmed(JiraConfirmedPlan(finalPlan, context.analysis.copy(category = category)))
    }
}

/** Shows [StartFromJiraPanel] centred in [project]'s window; [submitted] runs after the popup closes. */
fun showStartFromJiraPopup(project: Project, dir: Path, clipboard: String?, submitted: (JiraStartRequest) -> Unit) {
    lateinit var popup: JBPopup
    val panel = StartFromJiraPanel(dir, clipboardJiraInput(clipboard)) { req ->
        popup.closeOk(null)
        submitted(req)
    }
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, panel.inputField)
        .setRequestFocus(true).setResizable(true).setMovable(true).setCancelOnClickOutside(true)
        .createPopup()
    popup.showCenteredInCurrentWindow(project)
}

/** Shows [JiraReviewPanel] centred in [project]'s window; [confirmed] runs after the popup closes. */
fun showJiraReviewPopup(
    project: Project,
    context: JiraPreparedContext,
    request: JiraStartRequest,
    confirmed: (JiraConfirmedPlan) -> Unit,
) {
    lateinit var popup: JBPopup
    val panel = JiraReviewPanel(context, request) { plan ->
        popup.closeOk(null)
        confirmed(plan)
    }
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, panel.branchField)
        .setRequestFocus(true).setResizable(true).setMovable(true).setCancelOnClickOutside(true)
        .createPopup()
    popup.showCenteredInCurrentWindow(project)
}
