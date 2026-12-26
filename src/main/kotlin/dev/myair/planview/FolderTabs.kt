package dev.myair.planview

import javax.swing.Icon
import dev.myair.editor.folderIcon
import dev.myair.editor.FolderKind
import dev.myair.store.ProfileStore
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.DeprecatedVirtualFileSystem
import com.intellij.openapi.vfs.NonPhysicalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import dev.myair.MyAirSettings
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.editor.PlanStart
import dev.myair.editor.SessionTerminals
import dev.myair.folders.ChangeSource
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.NEW_SESSION_TITLE
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.PlanManager
import dev.myair.store.managerToolsRefusal
import java.util.concurrent.ConcurrentHashMap

/**
 * The tab of a folder [folderId] that has a manager session, a plan's or a review's. One instance per folder per IDE, for
 * its lifetime ([FolderTabs.file]): a [LightVirtualFile] compares by identity, so a tab open in a window is focused rather
 * than opened twice.
 */
abstract class FolderTabFile(val folderId: String, name: String) : LightVirtualFile(name, FileTypes.PLAIN_TEXT, ""), EditorHistoryManager.OptionallyIncluded {
    /** Which icon the tab has ([folderTabIcon]). */
    abstract val kind: FolderKind

    init {
        isWritable = false
    }

    /** `<protocol>://<folderId>`, saved with the open tabs and resolved on startup ([FolderTabFileSystem]). */
    override fun getPath() = folderId

    // Recent Files would hold this object and reopen it unchecked, as for a session tab.
    override fun isIncludedInEditorHistory(project: Project) = false
}

/** A folder tab's icon: its kind in the state of the sessions in the folder. */
fun folderTabIcon(file: FolderTabFile): Icon = folderIcon(file.kind, FolderMarks.state(file.folderId))

/** A folder tab's path names its folder by id alone. */
fun parseFolderTabPath(path: String): String {
    require(path.isNotEmpty() && path.none { it in "/?&" }) { "not a folder tab path: $path" }
    return path
}

/** Restores folder tabs after a restart: `<protocol>://<folderId>` resolves to that folder's one tab file ([fileOf]). */
abstract class FolderTabFileSystem(private val protocol: String, private val fileOf: (String) -> VirtualFile) : DeprecatedVirtualFileSystem(), NonPhysicalFileSystem {
    override fun getProtocol() = protocol

    override fun findFileByPath(path: String): VirtualFile {
        val folderId = parseFolderTabPath(path)
        ClaudeSessionsService.getInstance() // starts tracking which session each tab shows
        return fileOf(folderId)
    }

    override fun refresh(asynchronous: Boolean) {}
    override fun refreshAndFindFileByPath(path: String) = findFileByPath(path)
}

/**
 * Why a manager cannot start in the profile named [name]: [profiles] does not list it ([ProfileStore.byName]'s message),
 * it lacks My Air's MCP server ([managerToolsRefusal]), or either cannot be read (a broken `profiles.json` or
 * `.claude.json`: the failure's message); null when it can. Reads files: call it off the EDT.
 */
fun managerProfileRefusal(name: String, profiles: ProfileStore): String? = try {
    managerToolsRefusal(profiles.byName(name), profiles.defaultDir.resolveSibling(".claude.json"))
} catch (e: Exception) {
    e.message ?: e.toString()
}

/**
 * The tab file of each folder of one kind and the file of its manager session, one of each per folder per IDE. The manager's
 * file is never opened as a tab: the folder's tab shows its terminal, and `SessionTerminals` keys processes by file identity,
 * so a reopened tab finds the same file and binds a detached process again.
 */
class FolderTabs<F : FolderTabFile>(private val create: (String) -> F) {
    private val files = ConcurrentHashMap<String, F>()
    private val managers = ConcurrentHashMap<String, ClaudeSessionVirtualFile>()
    /** Arguments for a manager by folder id, added after `--session-id`/`--resume` when its file is next built ([takeFirstArgs]). */
    private val firstArgs = ConcurrentHashMap<String, List<String>>()

    fun file(folderId: String): F = files.computeIfAbsent(folderId, create)

    fun manager(folderId: String): ClaudeSessionVirtualFile? = managers[folderId]

    /** The manager's file while `SessionTerminals` has its process: identity matters only then. */
    fun running(folderId: String): ClaudeSessionVirtualFile? = managers[folderId]?.takeIf(SessionTerminals.getInstance()::runs)

    /**
     * The stored profile of the manager of [folderId] ([profile], read only then) when its start is to be checked
     * ([managerProfileRefusal]); null while its process runs and for `default`, which is never refused, so it binds at once.
     */
    fun profileToCheck(folderId: String, profile: () -> String): String? =
        if (running(folderId) != null) null else profile().takeUnless { it == DEFAULT_PROFILE }

    fun setManager(folderId: String, file: ClaudeSessionVirtualFile) {
        managers[folderId] = file
    }

    /** The arguments [adopt] left for the next start of the manager of [folderId], taken once; null when there are none. */
    fun takeFirstArgs(folderId: String): List<String>? = firstArgs.remove(folderId)

    /**
     * Binds [manager], just stored as the manager of [folderId] in place of the one bound before. [running] is the file of its
     * process in this IDE, kept as the manager's file so the tab binds that process rather than starting another; without one,
     * the process the tab starts gets [args] (a first prompt after `--`, flags before it). The previous manager's process runs
     * on detached, whatever the settings say: it may be the caller of the replacement, waiting for its answer.
     */
    fun adopt(folderId: String, manager: PlanManager, running: ClaudeSessionVirtualFile?, args: List<String>) {
        forgetManager(folderId)?.let(SessionTerminals.getInstance()::detach)
        if (running == null) firstArgs[folderId] = args
        else {
            check(running.sessionId == manager.session && SessionTerminals.getInstance().runs(running)) { "no process of session ${manager.session} in ${running.sessionId}'s file" }
            check(running.profile.name == manager.profile) { "session ${manager.session} runs in profile ${running.profile.name}, not ${manager.profile}" }
            firstArgs.remove(folderId)
            setManager(folderId, running)
        }
    }

    /**
     * Keeps for folder [folderId], which gets another manager, what its tab shows it as: a process taken over ([running])
     * goes on as it is, a session the tab starts takes the folder's look, else the one chosen for sessions.
     */
    fun keepLook(folderId: String, running: ClaudeSessionVirtualFile?) {
        val looks = FolderLookStore.getInstance()
        looks.keep(folderId, running?.look ?: managerLook(looks.read()[folderId], first = true, MyAirSettings.getInstance().sessionLook))
    }

    /**
     * The file of [manager], the manager of folder [folderId] as just stored, started with [args]; a new session ([newId])
     * is first filed in the folder, so the tree shows it there. It shows as [managerLook] says; without a conversation
     * to resume, the start counts as the manager's first.
     */
    fun managerFile(folderId: String, manager: PlanManager, newId: String, args: List<String>, planStart: PlanStart? = null): ClaudeSessionVirtualFile {
        if (manager.session == newId) ClaudeSessionsService.getInstance().updateFolders(ChangeSource.AUTO) { it.assign(newId, folderId) }
        val looks = FolderLookStore.getInstance()
        val look = managerLook(looks.read()[folderId], first = args.first() == "--session-id", MyAirSettings.getInstance().sessionLook)
        looks.keep(folderId, look)
        return ClaudeSessionVirtualFile(manager.session, manager.cwd, manager.project, ProfileStore.getInstance().byName(manager.profile), NEW_SESSION_TITLE, args, planStart = planStart, look = look).also { setManager(folderId, it) }
    }

    /**
     * Drops the manager's file of folder [folderId], returning it. The tab file stays for the IDE's lifetime, so a folder
     * that comes back (a history restore) is opened in the same tab rather than beside the one left showing it gone.
     */
    fun forgetManager(folderId: String): ClaudeSessionVirtualFile? = managers.remove(folderId)

    /** The tab whose manager [file] is; null for a session tab's file. */
    fun tabOf(file: ClaudeSessionVirtualFile): F? = managers.entries.firstOrNull { it.value === file }?.key?.let(::file)

    /**
     * Opens the tab of [folderId] in [project], or focuses it there, and returns its editor. A tab left showing its folder
     * gone, which came back since, is closed first, so it opens in a new editor.
     */
    inline fun <reified E : ManagerTabEditor> openHere(project: Project, folderId: String): E {
        val editors = FileEditorManager.getInstance(project)
        val file = file(folderId)
        if (editors.getAllEditors(file).filterIsInstance<E>().any { it.gone }) editors.closeFile(file)
        return editors.openFile(file, true).filterIsInstance<E>().single()
    }

    /** The open editors of the tab of [folderId] in every project of this IDE. */
    inline fun <reified E : FileEditor> editors(folderId: String): List<E> =
        ProjectManager.getInstance().openProjects.flatMap { FileEditorManager.getInstance(it).getAllEditors(file(folderId)).filterIsInstance<E>() }
}
