package dev.myair.actions

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.ProjectManager
import dev.myair.claude.LiveSessionRegistry
import dev.myair.editor.SessionTerminals
import dev.myair.planview.sessionFileOf
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ProfileStore
import java.nio.file.Path
import kotlin.io.path.isDirectory

/** Collects candidate repository directories across open projects, bound folders, and listed sessions. EDT. */
fun collectAllCandidateDirsOnEdt(): Set<Path> {
    val service = ClaudeSessionsService.getInstance()
    val sessionDirs = service.listed.flatMap { listOf(it.project, it.workDir) }
    val folderDirs = service.folders.all().mapNotNull { it.startDir?.let(Path::of) }.toList()
    val projectDirs = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath?.let(Path::of) }
    return (projectDirs + folderDirs + sessionDirs).mapTo(LinkedHashSet()) { it.toAbsolutePath().normalize() }
}

/** Collects active worktree references (running sessions, open tabs, detached terminals) on the EDT. */
fun collectActiveWorktreeRefsOnEdt(): List<ActiveWorktreeRef> {
    val service = ClaudeSessionsService.getInstance()
    val terminals = SessionTerminals.getInstance()
    val live = service.live
    val refs = ArrayList<ActiveWorktreeRef>()

    for (session in service.listed) {
        if (session.id in live) {
            refs += ActiveWorktreeRef(session.cwd, "Running session: ${session.title}")
            if (session.workDir != session.cwd) {
                refs += ActiveWorktreeRef(session.workDir, "Running session: ${session.title}")
            }
        }
    }
    for ((_, entry) in live) {
        refs += ActiveWorktreeRef(entry.cwd, "Running claude session (pid ${entry.pid})")
    }
    for (p in ProjectManager.getInstance().openProjects) {
        if (p.isDisposed) continue
        for (vf in FileEditorManager.getInstance(p).openFiles) {
            val sf = sessionFileOf(vf) ?: continue
            refs += ActiveWorktreeRef(sf.cwd, "Open tab: ${sf.title}")
        }
    }
    for ((_, file) in terminals.detached()) {
        refs += ActiveWorktreeRef(file.cwd, "Detached session: ${file.title}")
    }
    return refs
}

/**
 * The directories the `claude` processes of every profile started in, read from their registries now, as the service's
 * list may lag. Throws when one cannot be read: a worktree is not to be removed on the guess that nothing runs in it. Off the EDT.
 */
fun liveDirsNow(): List<Path> = ProfileStore.getInstance().all().map { it.dir.resolve("sessions") }.filter { it.isDirectory() }
    .flatMap { sessions -> LiveSessionRegistry(sessions).read().values.map { it.cwd } }

/** Open IntelliJ project directories on the EDT; linked worktrees opened as IDE windows are protected from deletion. */
fun collectOpenProjectDirsOnEdt(): List<Path> =
    ProjectManager.getInstance().openProjects
        .filterNot { it.isDisposed }
        .mapNotNull { it.basePath?.let { p -> Path.of(p).toAbsolutePath().normalize() } }
