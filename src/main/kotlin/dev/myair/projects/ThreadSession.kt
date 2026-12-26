package dev.myair.projects

import com.google.gson.JsonParser
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionProcesses
import dev.myair.store.ClaudeProject
import dev.myair.store.MODE_FLAG
import dev.myair.store.ProjectFiles
import dev.myair.store.ThreadRecord
import dev.myair.store.splitSettings
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * The thread [record] of the [project] of [folderId] as a tab runs its session after the job ended: with what the job ran
 * with, reports included, and never beside it. Reads files, so not for the EDT.
 */
class ThreadSession(private val files: ProjectFiles, val folderId: String, val record: ThreadRecord, private val project: ClaudeProject, private val processes: SessionProcesses = SessionProcesses.shared) {
    private val dir get() = files.threadDir(folderId, record.task)

    /** What the thread was started with: the hook that reports to the coordinator, the MCP servers left out, and that other sessions may write to it. */
    val settings: Path get() = existing("settings.json")

    /** The system prompt the thread was started with. */
    fun prompt(): String = existing("prompt.md").readText()

    val addDirs: List<String> get() = project.addDirs

    private fun existing(name: String) = dir.resolve(name).also { check(it.exists()) { "$it, which thread ${record.task} was started with, is gone" } }

    /**
     * The permission mode and effort the job ran with, which claude does not take over from a conversation it resumes, as it
     * does the model. claude keeps them with the job in [claudeHome]; of a job removed there the project's settings are left.
     */
    fun flags(claudeHome: Path): Map<String, String> {
        val state = record.job?.let { claudeHome.resolve("jobs").resolve(it).resolve("state.json") }?.takeIf { it.exists() }
        val started = state?.let { file ->
            val flags = JsonParser.parseString(file.readText()).asJsonObject.getAsJsonArray("respawnFlags") ?: return@let null
            splitSettings(flags.map { it.asString }).first
        } ?: listOfNotNull(MODE_FLAG to project.permissionMode, project.effort?.let { "--effort" to it }).toMap()
        return started - "--model"
    }

    private fun now(): ThreadRecord = checkNotNull(files.thread(folderId, record.task)) { "task ${record.task} has no thread any more" }

    /** The user or the coordinator stopped it since its last start. */
    fun stopped(): Boolean = now().stopped

    /** [startsNow], as the project's files are at this moment. */
    fun starting(): Boolean = files.snapshot(folderId).let { snapshot ->
        startsNow(checkNotNull(snapshot.threads.firstOrNull { it.task == record.task }) { "task ${record.task} has no thread any more" }, snapshot.reports[record.task], Instant.now())
    }

    /**
     * Runs [start], which starts a claude on [session], unless a job has the session, still exits with it or is about to get it: null then. The
     * project is locked until [live], the registry as it is, shows that claude, so that nobody wakes the thread meanwhile;
     * [ended] tells that it never will.
     */
    fun <T : Any> alone(session: String, live: () -> Map<String, LiveSession>, ended: () -> Boolean, start: () -> T): T? = files.locked(folderId) {
        // In this order: a job that registers between the two is seen by the second.
        if (starting() || live()[session] != null || processes.of(session) != null) return@locked null
        start().also {
            val until = Instant.now() + REGISTER_LIMIT
            while (live()[session] == null && !ended() && Instant.now() < until) Thread.sleep(50)
        }
    }

    private companion object {
        /** claude 2.1.358 takes 0.7 s. Below the 5 s others wait for the lock. */
        val REGISTER_LIMIT: Duration = Duration.ofSeconds(4)
    }
}
