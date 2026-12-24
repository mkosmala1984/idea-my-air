package dev.myair.actions

import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.tools.combined.CombinedBlockProducer
import com.intellij.diff.tools.combined.CombinedDiffVirtualFileImpl
import com.intellij.diff.tools.combined.CombinedPathBlockId
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.changes.ByteBackedContentRevision
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.changes.ChangesUtil
import com.intellij.openapi.vcs.changes.actions.diff.ChangeDiffRequestProducer
import com.intellij.openapi.vcs.changes.ui.ChangeDiffRequestChain
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.FileEditorOpenOptions
import com.intellij.openapi.vcs.history.VcsDiffUtil
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.vcsUtil.VcsUtil
import dev.myair.actions.FileChange.Kind
import dev.myair.claude.ClaudeSession
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.io.File
import java.nio.file.Path
import kotlin.io.path.exists

/** The file status the IDE colours [this] kind of change with. */
val Kind.status: FileStatus
    get() = when (this) {
        Kind.ADDED -> FileStatus.ADDED
        Kind.MODIFIED -> FileStatus.MODIFIED
        Kind.DELETED -> FileStatus.DELETED
        Kind.UNTRACKED -> FileStatus.UNKNOWN
    }

/**
 * [state]'s changes as the IDE's change views take them: the merge base read with `git show`, the work tree from disk,
 * each when a view shows it.
 */
private fun changesOf(state: GitState) =
    workTreeChanges(state.root, checkNotNull(state.changes) { "base ${state.base} names no commit" }, state.mergeBase, "${state.base} (merge base)")

/** [files] of the work tree [root] against [commit] (read with `git show`, named [label]), the work tree from disk, each when a view shows it. */
private fun workTreeChanges(root: Path, files: List<FileChange>, commit: String?, label: String): List<Change> {
    val number = object : VcsRevisionNumber {
        override fun asString() = label
        override fun compareTo(other: VcsRevisionNumber?) = 0
    }
    return files.map { change ->
        val path = VcsUtil.getFilePath(root.resolve(change.path), false)
        val before = if (change.kind.new) null else committed(root, checkNotNull(commit), number, change.path)
        Change(before, if (change.kind == Kind.DELETED) null else CurrentContentRevision.create(path), change.kind.status)
    }
}

/** Whether [this] kind of change has no file before it. */
private val Kind.new get() = this == Kind.ADDED || this == Kind.UNTRACKED

/** [file], relative to [root], as it was in [commit], read with `git show` when a view shows it, named [number]. */
private fun committed(root: Path, commit: String, number: VcsRevisionNumber, file: String): ByteBackedContentRevision {
    val path = VcsUtil.getFilePath(root.resolve(file), false)
    return object : ByteBackedContentRevision {
        override fun getContentAsBytes() = Git.show(root, commit, file)
        override fun getContent() = contentAsBytes.toString(path.charset)
        override fun getFile() = path
        override fun getRevisionNumber() = number
    }
}

/**
 * The diff of every file of [files], the changes of [commit] of the work tree [root] against its first parent
 * ([Git.commitChanges]), opened on the [selected] one in the editor's preview tab, as [showBaseDiff] opens its diffs.
 */
fun showCommitDiff(project: Project, root: Path, commit: Commit, files: List<FileChange>, selected: Int) {
    fun number(text: String) = object : VcsRevisionNumber {
        override fun asString() = text
        override fun compareTo(other: VcsRevisionNumber?) = 0
    }
    val short = commit.sha.take(7)
    val (parent, own) = number("$short^") to number(short)
    showInPreviewTab(project, "$short ${commit.subject}", selected) {
        files.map {
            val before = if (it.kind.new) null else committed(root, "${commit.sha}^", parent, it.path)
            Change(before, if (it.kind == Kind.DELETED) null else committed(root, commit.sha, own, it.path), it.kind.status)
        }
    }
}

/** [work] on [state]'s changes off the EDT, in a read action: each change looks its file up in the VFS; then [show] on the EDT. */
private fun <T> withChanges(project: Project, state: GitState, work: (List<Change>) -> T, show: (T) -> Unit) =
    background(project, "Reading changes", { runReadAction { work(changesOf(state)) } }, show)

/**
 * The diff of every file of [state]'s changes, opened on the [selected] one in the editor's preview tab, as the Commit
 * view opens its diffs: the next file shown replaces it until it is pinned by a double-click or an edit. Without Enable
 * preview tab (Settings › Editor Tabs) every diff gets a tab of its own, as every file does then.
 */
fun showBaseDiff(project: Project, state: GitState, selected: Int) = showInPreviewTab(project, "Changes vs ${state.base}", selected) { changesOf(state) }

/** As [showBaseDiff], the diff of every file of [state]'s uncommitted changes against HEAD, opened on the [selected] one. */
fun showUncommittedDiff(project: Project, state: GitState, selected: Int) = showInPreviewTab(project, "Uncommitted changes", selected) {
    workTreeChanges(state.root, checkNotNull(state.uncommitted) { "base ${state.base} names no commit" }, "HEAD", "HEAD")
}

/** The diffs of [changes], built off the EDT in a read action (each looks its file up in the VFS), titled [title], in the preview tab on the [selected] one. */
private fun showInPreviewTab(project: Project, title: String, selected: Int, changes: () -> List<Change>) {
    val producers = { runReadAction { changes().map { checkNotNull(ChangeDiffRequestProducer.create(project, it)) { "no diff for $it" } } } }
    background(project, "Reading changes", producers) {
        FileEditorManagerEx.getInstanceEx(project)
            .openFile(ChainDiffVirtualFile(ChangeDiffRequestChain(it, selected), title), null, FileEditorOpenOptions(requestFocus = true, reuseOpen = true, usePreviewTab = true))
    }
}

/** Every file of [state]'s changes in one editor tab, one under another: the IDE's combined diff. */
fun showCombinedBaseDiff(project: Project, state: GitState) {
    // As the platform's own ShowCombinedDiffAction.showDiff, which is internal.
    val blocks = { changes: List<Change> ->
        changes.map { CombinedBlockProducer(CombinedPathBlockId(ChangesUtil.getFilePath(it), it.fileStatus), checkNotNull(ChangeDiffRequestProducer.create(project, it)) { "no diff for $it" }) }
    }
    withChanges(project, state, blocks) {
        DiffEditorTabFilesManager.getInstance(project).showDiffFile(CombinedDiffVirtualFileImpl(project, it, "Changes vs ${state.base}"), true)
    }
}

/**
 * Combined diff of only the files of [state] whose repository-relative path is in [paths], titled [title]
 * (used for Review File Lenses / chapters and signal-only diff views).
 */
fun showFilteredBaseDiff(project: Project, state: GitState, paths: Set<String>, title: String) {
    val filtered = checkNotNull(state.changes) { "base ${state.base} names no commit" }.filter { it.path in paths }
    if (filtered.isEmpty()) return
    val blocks = {
        runReadAction {
            workTreeChanges(state.root, filtered, state.mergeBase, "${state.base} (merge base)").map {
                CombinedBlockProducer(CombinedPathBlockId(ChangesUtil.getFilePath(it), it.fileStatus), checkNotNull(ChangeDiffRequestProducer.create(project, it)) { "no diff for $it" })
            }
        }
    }
    background(project, "Reading changes", blocks) {
        DiffEditorTabFilesManager.getInstance(project).showDiffFile(CombinedDiffVirtualFileImpl(project, it, title), true)
    }
}

/** [state]'s changes as a tree of folders in a dialog, as Show Changes lists a commit's; a file opens its diff. */
fun showBaseChangesTree(project: Project, state: GitState) =
    withChanges(project, state, { it }) { VcsDiffUtil.showChangesDialog(project, "Changes vs ${state.base}", it) }

/** The `plannotator` on PATH, looked up once: one installed later shows after a restart. */
val plannotator: File? by lazy { PathEnvironmentVariableUtil.findInPath("plannotator.exe") }

/**
 * Plannotator's review of [state]'s work tree against its base in the browser: all changes since the base, committed or
 * not, as the diff views show them. It runs in a Terminal tab at the work tree, which shows its output and stops it.
 */
fun reviewInPlannotator(project: Project, state: GitState) {
    checkNotNull(plannotator) { "plannotator is not on PATH" }
    TerminalToolWindowManager.getInstance(project).createShellWidget(state.root.toString(), "Plannotator", true, true)
        .sendCommandToExecute("plannotator review --git --base ${checkNotNull(state.base)} --diff-type since-base")
}

/** On a session's menu: all changes of the [selected] session's folder against its base, in one tab. */
class ShowChangesVsBaseAction(private val selected: () -> List<ClaudeSession>) :
    DumbAwareAction("Show Changes vs Base", "Changes of the session's branch against the branch it started from", AllIcons.Actions.Diff) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        val sessions = selected()
        e.presentation.isVisible = sessions.size == 1
        e.presentation.isEnabled = sessions.singleOrNull()?.cwd?.exists() == true
    }
    override fun actionPerformed(e: AnActionEvent) = showChangesVsBase(e.project!!, selected().single().cwd)
}

/** All changes of the work tree of [cwd] against [base], by default the one its branch started from, in one tab; a message when there are none. */
fun showChangesVsBase(project: Project, cwd: Path, base: String? = null) =
    background(project, "Reading changes", { Git.state(cwd, base) }) { state ->
        when {
            state == null -> Messages.showErrorDialog(project, "$cwd is not in a git repository.", "No Changes")
            state.changes == null -> Messages.showErrorDialog(project, "${state.problem}.", "No Changes")
            state.changes.isEmpty() -> Messages.showInfoMessage(project, "No changes" + state.base?.let { " against $it" }.orEmpty() + ".", "No Changes")
            else -> showCombinedBaseDiff(project, state)
        }
    }
