package dev.myair.remarks

import com.intellij.collaboration.ui.codereview.comment.CodeReviewCommentTextFieldFactory
import com.intellij.collaboration.ui.codereview.comment.CodeReviewCommentUIUtil
import com.intellij.collaboration.ui.codereview.comment.CodeReviewSubmittableTextViewModelBase
import com.intellij.collaboration.ui.codereview.comment.CommentInputActionsComponentFactory
import com.intellij.collaboration.ui.codereview.diff.viewer.showCodeReview
import com.intellij.collaboration.ui.codereview.editor.CodeReviewCommentableEditorModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewComponentInlayRenderer
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorGutterControlsModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewInlayModel
import com.intellij.diff.DiffContext
import com.intellij.diff.DiffExtension
import com.intellij.diff.FrameDiffTool
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.LineRange
import com.intellij.diff.util.Side
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.impl.EditorComponentImpl
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.sessioninput.note
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.util.concurrent.TimeUnit
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel

private class RemarkedDiff(val project: Project, val session: RemarkedSession, val file: RemarkedFile)

private val REMARKED = Key.create<RemarkedDiff>("dev.myair.remarks")

/** Lets the user write remarks into the diff [request] shows, which is of [file], a file of a turn of [session]. */
fun takeRemarks(request: DiffRequest, project: Project, session: RemarkedSession, file: RemarkedFile) {
    request.putUserData(REMARKED, RemarkedDiff(project, session, file))
    request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf(PutRemarksAction(session)))
}

/** The remarks in the viewers of requests given to [takeRemarks]. The gutter, the shortcut and the menu item are the platform's own of code reviews. */
class RemarksDiffExtension : DiffExtension() {
    override fun onViewerCreated(viewer: FrameDiffTool.DiffViewer, context: DiffContext, request: DiffRequest) {
        val diff = request.getUserData(REMARKED) ?: return
        if (viewer !is DiffViewerBase) return
        val scope = service<RemarksScope>().child()
        val fields = RemarkFields(scope, diff)
        Disposer.register(viewer) {
            fields.keepOpen()
            scope.cancel()
        }
        scope.launch(Dispatchers.EDT, CoroutineStart.UNDISPATCHED) {
            viewer.showCodeReview(
                { editor, _, toLine, toLocation, _ -> RemarksModel(this, editor, diff, fields, { side, line -> toLine(side to line) }, toLocation) },
                { inlay -> CodeReviewComponentInlayRenderer(inlay.component(this)) },
            )
        }
    }
}

@Service(Service.Level.APP)
internal class RemarksScope(private val scope: CoroutineScope) {
    fun child() = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
}

/** The open text fields of one diff, which stay when its editors are laid out anew. EDT. */
private class RemarkFields(private val scope: CoroutineScope, private val diff: RemarkedDiff) {
    val open = MutableStateFlow<List<RemarkField>>(emptyList())

    fun edit(remark: Remark, new: Boolean) {
        val field = open.value.firstOrNull { it.remark.id == remark.id || new && it.new && it.remark.side == remark.side && it.remark.last == remark.last }
            ?: RemarkField(remark, new, diff, scope, ::close).also { added -> open.update { it + added } }
        field.requestFocus()
    }

    fun close(field: RemarkField) = open.update { it - field }

    /** What stands in the fields when the diff closes is kept as if it was saved. Waited for: the IDE may be exiting. */
    fun keepOpen() {
        val saved = open.value.mapNotNull { it.keep() }
        open.value = emptyList()
        for (saving in saved) runCatching { saving.get(SAVE_LIMIT_SECONDS, TimeUnit.SECONDS) }.onFailure { logger<Remarks>().warn("A remark was not saved while its diff closed", it) }
    }

    private companion object {
        const val SAVE_LIMIT_SECONDS = 3L
    }
}

/** A text field for [remark]. */
private class RemarkField(val remark: Remark, val new: Boolean, private val diff: RemarkedDiff, scope: CoroutineScope, private val close: (RemarkField) -> Unit) :
    CodeReviewSubmittableTextViewModelBase(diff.project, scope, remark.text) {
    /** Null when there is nothing new to keep. */
    fun keep() = text.value.takeIf { it.isNotBlank() && it != remark.text }?.let { Remarks.getInstance().keep(diff.session.id, remark.copy(text = it.trim())) }

    /** An emptied remark is left as it was: deleting has a button of its own. */
    private fun save() {
        val saving = keep() ?: return close(this)
        // A remark that cannot be saved stays in its field; [Remarks] says why.
        saving.whenComplete { _, e -> if (e == null) cs.launch(Dispatchers.EDT) { close(this@RemarkField) } }
    }

    fun component(scope: CoroutineScope): JComponent {
        val actions = CommentInputActionsComponentFactory.Config(
            primaryAction = MutableStateFlow(action(if (new) "Add Remark" else "Save Remark", ::save)),
            cancelAction = MutableStateFlow(action("Cancel") { close(this) }),
            submitHint = MutableStateFlow("${CommentInputActionsComponentFactory.submitShortcutText} to save"),
        )
        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            isOpaque = false
            add(caption(remark, true), BorderLayout.NORTH)
            val field = CodeReviewCommentTextFieldFactory.createIn(scope, this@RemarkField, actions)
            val editor = checkNotNull(UIUtil.findComponentOfType(field, EditorComponentImpl::class.java)) { "no text field for a remark" }.editor
            // The text comes into the field only after it is made.
            editor.contentComponent.addFocusListener(object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    editor.contentComponent.removeFocusListener(this)
                    editor.selectionModel.removeSelection()
                    editor.caretModel.moveToOffset(editor.document.textLength)
                }
            })
            add(field, BorderLayout.CENTER)
        }
    }

    private fun action(name: String, run: () -> Unit): Action = object : AbstractAction(name) {
        override fun actionPerformed(e: ActionEvent) = run()
    }
}

/** Something about a remark below a line of an editor. */
private class RemarkInlay(override val key: Any, line: Int, override val isVisible: StateFlow<Boolean>, private val build: (CoroutineScope) -> JComponent) : CodeReviewInlayModel {
    override val line: StateFlow<Int?> = MutableStateFlow(line)
    fun component(scope: CoroutineScope): JComponent = CodeReviewCommentUIUtil.createEditorInlayPanel(Narrowing(build(scope)))
}

/** Wrapped text asks for at least the width it has, which kept an inlay as wide as its editor once was. */
private class Narrowing(content: JComponent) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(8, 12)
        add(content, BorderLayout.CENTER)
    }

    override fun getMinimumSize() = Dimension(0, super.getMinimumSize().height)
}

/** The remarks of one [editor], whose lines [toLine] and [toLocation] translate from and to those of the two sides. */
private class RemarksModel(
    scope: CoroutineScope, private val editor: Editor, private val diff: RemarkedDiff, private val fields: RemarkFields,
    private val toLine: (Side, Int) -> Int?, private val toLocation: (Int) -> Pair<Side, Int>?,
) : CodeReviewEditorModel<RemarkInlay>, CodeReviewCommentableEditorModel.WithMultilineComments {
    private val file = diff.file
    private val folded = MutableStateFlow<Set<Int>>(emptySet())

    /** The remarks of this editor by the line they stand below; those being edited are in [RemarkFields.open]. */
    private val shown: StateFlow<List<Pair<Int, Remark>>> = combine(diff.session.remarks, fields.open) { all, open ->
        val edited = open.map { it.remark.id }.toSet()
        all.filter { file.holds(it) && it.id !in edited }.mapNotNull { remark -> lineOf(remark)?.let { it to remark } }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val opened: StateFlow<List<Pair<Int, RemarkField>>> = fields.open.map { open -> open.mapNotNull { field -> lineOf(field.remark)?.let { it to field } } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val inlays: StateFlow<Collection<RemarkInlay>> = combine(shown, opened) { shown, opened ->
        shown.map { (line, remark) -> RemarkInlay(remark, line, folded.map { line !in it }.stateIn(scope, SharingStarted.Eagerly, line !in folded.value)) { shownRemark(remark) } } +
            opened.map { (line, field) -> RemarkInlay(field, line, MutableStateFlow(true), field::component) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val gutterControlsState: StateFlow<CodeReviewEditorGutterControlsModel.ControlsState?> = combine(shown, opened) { shown, opened ->
        object : CodeReviewEditorGutterControlsModel.ControlsState {
            override val linesWithComments = shown.mapTo(HashSet()) { it.first }
            override val linesWithNewComments = opened.mapTo(HashSet()) { it.first }
            override fun isLineCommentable(lineIdx: Int) = located(lineIdx) != null
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private fun lineOf(remark: Remark) = toLine(if (remark.side == RemarkSide.BEFORE) Side.LEFT else Side.RIGHT, file.placeOf(remark).last)

    private fun located(line: Int): Pair<RemarkSide, Int>? = toLocation(line)
        ?.let { (side, at) -> (if (side == Side.LEFT) RemarkSide.BEFORE else RemarkSide.AFTER) to at }?.takeIf { (side, at) -> file.has(side, at) }

    override fun canCreateComment(lineIdx: Int) = located(lineIdx) != null

    override fun canCreateComment(lineRange: LineRange) = remarkedLines(selected(lineRange), ::located) != null

    override fun requestNewComment(lineIdx: Int) = open(lineIdx..lineIdx)

    override fun requestNewComment(lineRange: LineRange) = open(selected(lineRange))

    private fun open(lines: IntRange) {
        val (side, first, last) = remarkedLines(lines, ::located) ?: return
        fields.edit(file.remark(side, first, last), new = true)
    }

    /** The platform counts the last line in, also when the selection ends right before its first character. */
    private fun selected(lines: LineRange): IntRange {
        val end = editor.selectionModel.selectionEnd
        val untouched = lines.end > lines.start && editor.selectionModel.hasSelection() && lines.end < editor.document.lineCount && editor.document.getLineStartOffset(lines.end) == end
        return lines.start..if (untouched) lines.end - 1 else lines.end
    }

    override fun cancelNewComment(lineIdx: Int) {
        opened.value.firstOrNull { it.first == lineIdx }?.let { fields.close(it.second) }
    }

    override fun toggleComments(lineIdx: Int) = folded.update { if (lineIdx in it) it - lineIdx else it + lineIdx }

    private fun shownRemark(remark: Remark): JComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
        isOpaque = false
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(caption(remark, file.placeOf(remark).found), BorderLayout.WEST)
            add(JPanel(HorizontalLayout(JBUI.scale(8))).apply {
                isOpaque = false
                add(ActionLink("Edit") { fields.edit(remark, new = false) })
                add(ActionLink("Delete") { Remarks.getInstance().delete(diff.session.id, remark.id) })
            }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(note(remark.text, color = UIUtil.getLabelForeground()), BorderLayout.CENTER)
    }
}

/** Says which lines a remark is about; it stands below the last one, or elsewhere when they are not [found] in this diff. */
private fun caption(remark: Remark, found: Boolean) = JBLabel("Remark on ${remark.place}" + if (found) "" else ", which are not in this diff").apply { foreground = UIUtil.getContextHelpForeground() }
