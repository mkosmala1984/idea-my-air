package dev.myair.sessionpage

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.MessageDiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import dev.myair.remarks.RemarkedFile
import dev.myair.remarks.RemarkedSession
import dev.myair.remarks.takeRemarks
import dev.myair.sessionview.ChangedFile
import dev.myair.sessionview.FileContent
import dev.myair.sessionview.FileVersions
import dev.myair.sessionview.shownPath
import java.nio.file.Path
import java.util.function.IntUnaryOperator

/** What stands above the diff of one file of a turn and above its two sides; [before] and [after] are null for a file there was not. */
data class TurnDiff(val title: String, val beforeTitle: String, val afterTitle: String, val before: String?, val after: String?)

/** The diff of [versions], null when claude recorded only that the file changed. It says so where the sides are not the whole files. */
fun turnDiff(versions: FileVersions, dir: Path): TurnDiff? {
    val shown = shownPath(versions.file.path, dir)
    val before = versions.before
    val after = versions.after
    if (before == null || after == null) {
        val (old, new) = versions.parts ?: return null
        return TurnDiff("$shown (the changed parts)", "Before the turn, the changed parts only", "After Claude's changes, the changed parts only", old, new)
    }
    fun title(content: FileContent, side: String, none: String) = if (content.text == null) none else side
    return TurnDiff(
        shown, title(before, "Before the turn", "No file before the turn"),
        title(after, if (versions.mixed) "After Claude's changes, with others made in between" else "After Claude's changes in the turn", "Deleted in the turn"),
        before.text, after.text,
    )
}

/** One diff of a file of [turn], or a chain of them shown from the [first] on, as an editor tab that takes remarks for [session]. EDT. */
internal fun turnDiffFile(project: Project, turn: String, versions: List<FileVersions>, session: RemarkedSession, first: Int): ChainDiffVirtualFile {
    val dir = session.dir
    val requests = versions.map { file ->
        turnDiff(file, dir)?.let { diff ->
            val whole = file.before != null && file.after != null
            request(project, file.file, diff, whole).also { takeRemarks(it, project, session, RemarkedFile(turn, file.file.path, shownPath(file.file.path, dir), diff.before, diff.after, whole)) }
        }
            ?: MessageDiffRequest(shownPath(file.file.path, dir), "Claude recorded that this file was ${file.file.state.wire}, but not its lines.")
    }
    val title = if (versions.size == 1) shownPath(versions[0].file.path, dir).substringAfterLast('/') else "${versions.size} files of a turn"
    return object : ChainDiffVirtualFile(SimpleDiffRequestChain(requests, first), title) {
        // The IDE would take the path above the diff and cut it at its end, where the name of the file is.
        override fun getEditorTabName(project: Project, editors: List<FileEditor>) = title
    }
}

private fun request(project: Project, file: ChangedFile, diff: TurnDiff, whole: Boolean): DiffRequest {
    val type = FileTypeManager.getInstance().getFileTypeByFileName(file.path.replace('\\', '/').substringAfterLast('/'))
    val contents = DiffContentFactory.getInstance()
    fun side(text: String?): DiffContent = (if (text == null) contents.createEmpty() else contents.create(project, text, type)).also {
        // The parts of a file would be numbered from 1.
        if (!whole) it.putUserData(DiffUserDataKeysEx.LINE_NUMBER_CONVERTOR, IntUnaryOperator { -1 })
    }
    return SimpleDiffRequest(diff.title, side(diff.before), side(diff.after), diff.beforeTitle, diff.afterTitle)
}
