package dev.myair.service

import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.ProjectManager
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.shownBy
import dev.myair.actions.Git
import dev.myair.editor.SessionTerminals
import dev.myair.editor.TabMark
import dev.myair.editor.projectBase
import dev.myair.editor.tabMark
import dev.myair.planview.shownSessionFiles
import dev.myair.planview.tabFileOf
import dev.myair.tabs.TabsSync
import java.nio.file.Path

const val NEW_SESSION_TITLE = "New session"

/** What a tab shows: its session, that session's title and the status of the process the tab shows it through. */
data class TabTarget(val sessionId: String, val title: String, val status: SessionStatus?)

/**
 * What a tab running process [pid], attached to [job] if any, shows now ([shownBy]). `/clear` and `/resume` keep the
 * process but switch its session, which the registry reports under the same pid; `/bg` parks it into a job's session. A
 * process not (or no longer) registered keeps its session, without a status.
 */
fun retarget(sessionId: String, title: String, pid: Long?, job: String?, live: Map<String, LiveSession>, titles: Map<String, String>): TabTarget {
    val shown = live.shownBy(pid, job)
    val current = shown?.key ?: sessionId
    return TabTarget(current, titles[current] ?: if (current == sessionId) title else NEW_SESSION_TITLE, shown?.value?.status)
}

/**
 * Points every open session tab and plan tab's manager, and every detached session ([SessionTerminals.detached]), at the
 * session its process shows now, with that session's title, status, [unread] and [TabMark] (from where it works,
 * [workDirs], else where the tab started, and the work trees [heads] holds), and publishes the tabs to the other IDEs when
 * a session or title changed. Returns the session switches, from to to.
 */
fun retargetOpenTabs(
    live: Map<String, LiveSession>, titles: Map<String, String>, unread: Set<String>, workDirs: Map<String, Path>, heads: Map<Path, Git.Head?>,
): List<Pair<String, String>> {
    var changed = false
    val switched = ArrayList<Pair<String, String>>()
    for (project in ProjectManager.getInstance().openProjects) {
        val editors = FileEditorManagerEx.getInstanceEx(project)
        val base = projectBase(project)
        val open = shownSessionFiles(editors)
        for (file in open + SessionTerminals.getInstance().detached().filter { it.first == project }.map { it.second }) {
            // By pid or job rather than session id: another process may run the same session ("Open Anyway").
            val (sessionId, title, registered) = retarget(file.sessionId, file.title, file.pid, file.job, live, titles)
            val status = registered ?: if (SessionTerminals.getInstance().waitsForTrust(file)) SessionStatus.NEEDS_INPUT else null
            val isUnread = sessionId in unread
            val mark = tabMark(file.project, heads[workDirs[sessionId] ?: file.cwd], heads[file.project], base, heads[base])
            if (sessionId == file.sessionId && title == file.title && status == file.status && isUnread == file.unread && mark == file.mark) continue
            if (sessionId != file.sessionId) switched += file.sessionId to sessionId
            // Other IDEs list tabs by session and title only, so a status change alone is not published.
            if (sessionId != file.sessionId || title != file.title) changed = true
            file.sessionId = sessionId
            file.title = title
            file.status = status
            file.unread = isUnread
            file.mark = mark
            if (file in open) editors.updateFilePresentation(tabFileOf(file))
        }
    }
    if (changed) TabsSync.getInstance().publish()
    return switched
}
