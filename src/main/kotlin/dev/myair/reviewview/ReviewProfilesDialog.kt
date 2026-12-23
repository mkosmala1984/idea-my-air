package dev.myair.reviewview

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_MEDIUM
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.myair.actions.MODELS
import dev.myair.actions.OWN_SETTING
import dev.myair.actions.profileComboBox
import dev.myair.prompt.Chip
import dev.myair.review.REVIEWER_PROMPT_VARS
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.EFFORTS
import dev.myair.store.ReviewProfile
import dev.myair.store.Reviewer
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import kotlin.io.path.exists

/**
 * Configures `~/.my-air/review-profiles.json`: a split view with reviewer profiles on the left and the selected
 * profile's reviewers on the right. Returns the updated list and the selected profile name on OK, or null on cancel.
 */
class ReviewProfilesDialog(
    private val project: Project,
    initial: List<ReviewProfile>,
    private val initialSelected: String?,
    private val file: Path,
    private val onEditWithAgent: (() -> Unit)? = null,
) : DialogWrapper(project, true) {
    private val profilesModel = CollectionListModel(initial.toMutableList())
    private val reviewersModel = CollectionListModel<Reviewer>()
    private var syncingReviewers = false

    private val profilesList = JBList(profilesModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = "No reviewer profiles"
        cellRenderer = object : ColoredListCellRenderer<ReviewProfile>() {
            override fun customizeCellRenderer(list: JList<out ReviewProfile>, value: ReviewProfile, index: Int, selected: Boolean, hasFocus: Boolean) {
                append(value.name)
                val count = value.reviewers.size
                append("  $count ${if (count == 1) "reviewer" else "reviewers"}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
    }

    private val reviewersHeader = JBLabel("Reviewers").apply { border = JBUI.Borders.emptyBottom(4) }

    private val reviewersList = JBList(reviewersModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = "No reviewers in this profile"
        cellRenderer = object : ColoredListCellRenderer<Reviewer>() {
            override fun customizeCellRenderer(list: JList<out Reviewer>, value: Reviewer, index: Int, selected: Boolean, hasFocus: Boolean) {
                append(value.name)
                val summary = reviewerSummary(value)
                if (summary.isNotEmpty()) append("  $summary", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
    }

    init {
        title = "Reviewer Profiles"
        profilesList.addListSelectionListener {
            if (!it.valueIsAdjusting) loadSelectedProfileReviewers()
        }
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                renameProfile()
                return true
            }
        }.installOn(profilesList)
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                editReviewer()
                return true
            }
        }.installOn(reviewersList)
        init()
        if (profilesModel.size > 0) {
            val idx = initialSelected?.let { name -> profilesModel.items.indexOfFirst { it.name == name } }?.takeIf { it >= 0 } ?: 0
            profilesList.selectedIndex = idx
        } else {
            loadSelectedProfileReviewers()
        }
    }

    override fun createCenterPanel(): JComponent {
        val left = JPanel(BorderLayout()).apply {
            add(JBLabel("Profiles").apply { border = JBUI.Borders.emptyBottom(4) }, BorderLayout.NORTH)
            add(
                ToolbarDecorator.createDecorator(profilesList)
                    .setAddAction { addProfile() }
                    .setEditAction { renameProfile() }
                    .setRemoveAction { removeProfile() }
                    .createPanel(),
                BorderLayout.CENTER,
            )
        }
        val right = JPanel(BorderLayout()).apply {
            add(reviewersHeader, BorderLayout.NORTH)
            add(
                ToolbarDecorator.createDecorator(reviewersList)
                    .setAddAction { addReviewer() }
                    .setAddActionUpdater { profilesList.selectedIndex >= 0 }
                    .setEditAction { editReviewer() }
                    .setEditActionUpdater { reviewersList.selectedIndex >= 0 }
                    .setRemoveAction { removeReviewer() }
                    .setMoveUpAction { moveReviewer(-1) }
                    .setMoveDownAction { moveReviewer(1) }
                    .createPanel(),
                BorderLayout.CENTER,
            )
        }
        val splitter = JBSplitter(false, 0.32f).apply {
            firstComponent = left
            secondComponent = right
            preferredSize = Dimension(JBUI.scale(760), JBUI.scale(420))
        }
        val footer = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4))).apply {
            border = JBUI.Borders.emptyTop(6)
            add(JBLabel("$file").apply { foreground = UIUtil.getContextHelpForeground() })
            if (file.exists()) {
                add(ActionLink("Open JSON") {
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)?.let { vf ->
                        OpenFileDescriptor(project, vf).navigate(true)
                        close(CANCEL_EXIT_CODE)
                    }
                })
            }
            add(ActionLink("Copy path") {
                CopyPasteManager.getInstance().setContents(StringSelection(file.toString()))
            })
            add(ActionLink("Reveal file") {
                if (file.exists()) RevealFileAction.openFile(file) else RevealFileAction.openDirectory(file.parent)
            })
            onEditWithAgent?.let { ask ->
                add(ActionLink("Edit with Claude") {
                    close(CANCEL_EXIT_CODE)
                    ask()
                })
            }
        }
        return JPanel(BorderLayout()).apply {
            add(splitter, BorderLayout.CENTER)
            add(footer, BorderLayout.SOUTH)
        }
    }

    private fun selectedProfileIndex(): Int = profilesList.selectedIndex

    private fun loadSelectedProfileReviewers() {
        syncingReviewers = true
        try {
            val profile = profilesList.selectedValue
            if (profile == null) {
                reviewersHeader.text = "Reviewers"
                reviewersList.emptyText.text = "Select or add a profile"
                reviewersModel.replaceAll(emptyList())
            } else {
                reviewersHeader.text = "Reviewers of ${profile.name}"
                reviewersList.emptyText.text = "No reviewers in ${profile.name}"
                reviewersModel.replaceAll(profile.reviewers)
            }
        } finally {
            syncingReviewers = false
        }
    }

    private fun saveReviewersToSelectedProfile() {
        if (syncingReviewers) return
        val idx = selectedProfileIndex().takeIf { it >= 0 } ?: return
        val current = profilesModel.getElementAt(idx)
        profilesModel.setElementAt(current.copy(reviewers = reviewersModel.items.toList()), idx)
    }

    private fun profileNames() = profilesModel.items.map { it.name }.toSet()

    private fun addProfile() {
        val name = ProfileNameDialog(null, profileNames(), "New Reviewer Profile").profileName() ?: return
        profilesModel.add(ReviewProfile(name, emptyList()))
        profilesList.selectedIndex = profilesModel.size - 1
    }

    private fun renameProfile() {
        val idx = selectedProfileIndex().takeIf { it >= 0 } ?: return
        val current = profilesModel.getElementAt(idx)
        val name = ProfileNameDialog(current.name, profileNames() - current.name, "Rename Reviewer Profile").profileName() ?: return
        profilesModel.setElementAt(current.copy(name = name), idx)
        reviewersHeader.text = "Reviewers of $name"
    }

    private fun removeProfile() {
        val idx = selectedProfileIndex().takeIf { it >= 0 } ?: return
        profilesModel.remove(idx)
        if (profilesModel.size > 0) {
            profilesList.selectedIndex = idx.coerceAtMost(profilesModel.size - 1)
        } else {
            loadSelectedProfileReviewers()
        }
    }

    private fun reviewerNames() = reviewersModel.items.map { it.name }.toSet()

    private fun addReviewer() {
        if (selectedProfileIndex() < 0) return
        val reviewer = ReviewerDialog(null, reviewerNames(), "New Reviewer").reviewer() ?: return
        reviewersModel.add(reviewer)
        saveReviewersToSelectedProfile()
        reviewersList.selectedIndex = reviewersModel.size - 1
    }

    private fun editReviewer() {
        val idx = reviewersList.selectedIndex.takeIf { it >= 0 } ?: return
        val current = reviewersModel.getElementAt(idx)
        val updated = ReviewerDialog(current, reviewerNames() - current.name, "Edit Reviewer").reviewer() ?: return
        reviewersModel.setElementAt(updated, idx)
        saveReviewersToSelectedProfile()
    }

    private fun removeReviewer() {
        val idx = reviewersList.selectedIndex.takeIf { it >= 0 } ?: return
        reviewersModel.remove(idx)
        saveReviewersToSelectedProfile()
        if (reviewersModel.size > 0) {
            reviewersList.selectedIndex = idx.coerceAtMost(reviewersModel.size - 1)
        }
    }

    private fun moveReviewer(delta: Int) {
        val idx = reviewersList.selectedIndex.takeIf { it >= 0 } ?: return
        val target = idx + delta
        if (target !in 0 until reviewersModel.size) return
        reviewersModel.exchangeRows(idx, target)
        saveReviewersToSelectedProfile()
        reviewersList.selectedIndex = target
    }

    /** Returns the updated profiles and the selected profile name on OK, or null on cancel. */
    fun showAndGetResult(): Pair<List<ReviewProfile>, String?>? {
        if (!showAndGet()) return null
        return profilesModel.items.toList() to profilesList.selectedValue?.name
    }
}

private fun reviewerSummary(r: Reviewer): String {
    val meta = listOfNotNull(r.model, r.effort, r.profile).joinToString(" · ")
    val head = r.prompt.lineSequence().firstOrNull()?.trim().orEmpty().let { if (it.length > 50) it.take(50) + "…" else it }
    return listOf(meta, head).filter { it.isNotEmpty() }.joinToString(" — ")
}

private class ProfileNameDialog(
    initial: String?,
    private val takenNames: Set<String>,
    dialogTitle: String,
) : DialogWrapper(true) {
    private var name = initial.orEmpty()

    init {
        title = dialogTitle
        init()
    }

    override fun createCenterPanel() = panel {
        row("Profile name:") {
            textField().bindText(::name).columns(COLUMNS_MEDIUM).focused().validationOnApply {
                when (it.text.trim()) {
                    "" -> error("Enter a profile name")
                    in takenNames -> error("Another profile has this name")
                    else -> null
                }
            }
        }
    }

    fun profileName(): String? = if (showAndGet()) name.trim() else null
}

private class ReviewerDialog(
    reviewer: Reviewer?,
    private val takenNames: Set<String>,
    dialogTitle: String,
) : DialogWrapper(true) {
    private var name = reviewer?.name.orEmpty()
    private var model: String? = reviewer?.model.orEmpty()
    private var effort: String? = reviewer?.effort.orEmpty()
    private var profile: String = reviewer?.profile ?: DEFAULT_PROFILE
    private var prompt = reviewer?.prompt.orEmpty()
    private lateinit var promptArea: JBTextArea

    init {
        title = dialogTitle
        init()
    }

    override fun createCenterPanel() = panel {
        row("Name:") {
            textField().bindText(::name).columns(COLUMNS_MEDIUM).focused().validationOnApply {
                when (it.text.trim()) {
                    "" -> error("Enter a reviewer name")
                    in takenNames -> error("Another reviewer in this profile has this name")
                    else -> null
                }
            }
        }
        row("Model:") {
            comboBox((listOf("") + MODELS + listOfNotNull(model)).distinct(), textListCellRenderer { it?.ifEmpty { OWN_SETTING } })
                .applyToComponent { isEditable = true }
                .bindItem(::model)
                .comment("An alias, or a model's full name typed in.")
        }
        row("Effort:") {
            comboBox(listOf("") + EFFORTS, textListCellRenderer { it?.ifEmpty { OWN_SETTING } }).bindItem(::effort)
        }
        row("Profile:") {
            profileComboBox(::profile)
        }
        row("Prompt:") {
            promptArea = textArea()
                .bindText(::prompt)
                .rows(10)
                .columns(55)
                .align(Align.FILL)
                .applyToComponent {
                    lineWrap = true
                    wrapStyleWord = true
                }
                .comment("The reviewer's first message. Placeholders like {{range}} are expanded when a run starts.")
                .validationOnApply { if (it.text.isBlank()) error("Enter a prompt") else null }
                .component
        }.resizableRow()
        row("") {
            val chips = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(4))).apply {
                isOpaque = false
                add(JBLabel("Insert:").apply { foreground = UIUtil.getContextHelpForeground() })
                for (v in REVIEWER_PROMPT_VARS) {
                    add(Chip(null) { insertPlaceholder(v.placeholder) }.apply {
                        text = v.placeholder
                        chevron = false
                        selected = true
                        toolTipText = v.description
                        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    })
                }
            }
            cell(chips).align(AlignX.FILL)
        }
    }

    private fun insertPlaceholder(placeholder: String) {
        val start = promptArea.selectionStart
        val end = promptArea.selectionEnd
        promptArea.replaceRange(placeholder, start, end)
        promptArea.caretPosition = start + placeholder.length
        promptArea.requestFocusInWindow()
    }

    fun reviewer(): Reviewer? {
        if (!showAndGet()) return null
        return Reviewer(
            name = name.trim(),
            prompt = prompt.trim(),
            model = model?.trim()?.takeIf { it.isNotEmpty() },
            effort = effort?.takeIf { it.isNotEmpty() },
            profile = profile.takeIf { it != DEFAULT_PROFILE },
        )
    }
}
