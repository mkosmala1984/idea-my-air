package dev.myair.folders

import dev.myair.store.writeAtomically
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText

/** What made a change to `structure.json` or a plan file; snapshot names carry it, so an undo can find the change it is after. */
enum class ChangeSource {
    /** A tree action or drop. */
    UI,

    /** The plugin filing a session by itself: a `/clear` carrying its folder over, a plan's new manager, or a migration. */
    AUTO,

    /** An agent's change list. */
    MCP,

    /** A folder an agent's brief named and created. */
    BRIEF,

    /** A snapshot restored. */
    RESTORE;

    val label = name.lowercase()
}

/**
 * `structure.json` + per-plan files (`plans/<folderId>.json`), shared by every IDE. Each change re-reads the files
 * before applying, snapshots only what actually changed (per-plan history in `plans/history/`, folder skeleton history
 * in `history/`), and writes atomically. Inline plans from legacy v3–v5 `structure.json` are migrated once on read.
 */
class StructureStore(
    val file: Path,
    val history: StructureHistory = StructureHistory(file.resolveSibling("history")),
    val plans: PlanFilesStore = PlanFilesStore(file.resolveSibling("plans")),
) {
    init {
        file.parent.createDirectories()
    }

    @Synchronized
    fun read(): SessionFolders {
        if (!file.exists()) return SessionFolders()
        val text = file.readText()
        val folders = SessionFolders.parse(text) { id -> plans.read(id) }
        if (SessionFolders.hasInlinePlans(text)) {
            history.snapshot(text, ChangeSource.AUTO)
            folders.all().forEach { f -> f.plan?.let { plans.write(f.id, it, ChangeSource.AUTO) } }
            writeAtomically(file, folders.toExternalJson())
        }
        return folders
    }

    @Synchronized
    fun update(source: ChangeSource, op: (SessionFolders) -> SessionFolders): SessionFolders {
        val existed = file.exists()
        val before = read()
        val beforeSkeleton = if (existed) file.readText() else null
        val after = op(before)
        if (after == before) return after
        val beforePlans = before.all().filter { it.plan != null }.associate { it.id to it.plan!! }
        val afterPlans = after.all().filter { it.plan != null }.associate { it.id to it.plan!! }
        for ((id, plan) in afterPlans) {
            if (beforePlans[id] != plan) plans.write(id, plan, source)
        }
        for (id in beforePlans.keys - afterPlans.keys) {
            plans.delete(id, source)
        }
        val afterSkeleton = after.toExternalJson()
        if (beforeSkeleton != afterSkeleton) {
            if (beforeSkeleton != null) history.snapshot(beforeSkeleton, source)
            writeAtomically(file, afterSkeleton)
        }
        return after
    }
}
