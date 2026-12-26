package dev.myair.editor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.concurrency.AppExecutorUtil
import dev.myair.actions.Git
import java.nio.file.Path
import java.time.Duration
import javax.swing.Timer
import kotlin.io.path.isDirectory

/**
 * What [SessionHeader] says of the directory a session works in, as read at one moment: whether the directory [exists], the
 * work tree it lies in and its branch ([head], null outside a repository), the short commit a detached HEAD is at
 * ([detachedAt]), the main checkout a linked worktree belongs to ([linkedTo], null in a main checkout) and the uncommitted
 * [lines] (null outside a repository, before the first commit, and when [problem] says why they cannot be read).
 */
data class WorkTree(
    val exists: Boolean,
    val head: Git.Head? = null,
    val detachedAt: String? = null,
    val linkedTo: Path? = null,
    val lines: Git.UncommittedLines? = null,
    val problem: String? = null,
)

/** Reads the [WorkTree] of [dir], running git: off the EDT. */
fun readWorkTree(dir: Path): WorkTree {
    var read = WorkTree(dir.isDirectory())
    try {
        val head = Git.head(dir) ?: return read
        read = read.copy(head = head, linkedTo = Git.linkedTo(head.root))
        if (head.branch == null) read = read.copy(detachedAt = Git.shortHead(head.root))
        return read.copy(lines = Git.uncommittedLines(head.root))
    } catch (e: Exception) {
        // Git's answer about a directory others change meanwhile: the header says that it is missing, and why.
        logger<WorkTree>().warn("Cannot read the work tree of $dir", e)
        return read.copy(problem = e.message ?: e.toString())
    }
}

/** How long a header waits with its next reading, [since] the last one ended, which [took] so long: a slow repository is asked less often. */
fun readingDelay(since: Duration, took: Duration): Duration =
    (maxOf(SOONEST, took.multipliedBy(10)) - since).coerceAtLeast(Duration.ZERO)

private val SOONEST = Duration.ofSeconds(2)

/** For what tells nobody: an edit by the user, a commit made in another program. */
private val EVERY = Duration.ofSeconds(15)

/**
 * Keeps the [WorkTree] of one header's directory up to date, and calls [onRead] when it is another. It reads only while the
 * header is on the screen ([showing]): when it comes there, when its session changed ([follow]) and every 15 s. EDT only.
 */
internal class WorkTreeWatch(private val onRead: () -> Unit) {
    private class Reading(val dir: Path, val tree: WorkTree, val ended: Long, val took: Duration)

    private var dir: Path? = null
    private var sign: Any? = null
    private var shows = false
    private var reading = false
    private var again = false
    private var last: Reading? = null
    private val timer = Timer(0) { read() }.apply { isRepeats = false }

    /** The last reading of [dir], null before the first. */
    fun of(dir: Path): WorkTree? = last?.takeIf { it.dir == dir }?.tree

    /** The session works in [dir] now; another [sign] than before means it did something, which may have changed files. */
    fun follow(dir: Path, sign: Any?) {
        if (dir == this.dir && sign == this.sign) return
        this.dir = dir
        this.sign = sign
        if (shows) soon()
    }

    fun showing(on: Boolean) {
        if (on == shows) return
        shows = on
        if (on) soon() else timer.stop()
    }

    private fun soon() {
        if (reading) again = true else schedule(delay())
    }

    private fun delay(): Duration = last?.takeIf { it.dir == dir }
        ?.let { readingDelay(Duration.ofNanos(System.nanoTime() - it.ended), it.took) } ?: Duration.ZERO

    private fun schedule(delay: Duration) {
        timer.stop()
        timer.initialDelay = delay.toMillis().toInt()
        timer.start()
    }

    private fun read() {
        val dir = this.dir ?: return
        reading = true
        again = false
        READER.execute {
            val began = System.nanoTime()
            val tree = readWorkTree(dir)
            val ended = System.nanoTime()
            ApplicationManager.getApplication().invokeLater({
                reading = false
                val before = of(dir)
                last = Reading(dir, tree, ended, Duration.ofNanos(ended - began))
                if (tree != before && dir == this.dir) onRead()
                if (shows) schedule(if (again) delay() else EVERY)
            }, ModalityState.any())
        }
    }

    private companion object {
        val READER = AppExecutorUtil.createBoundedApplicationPoolExecutor("My Air session headers", 2)
    }
}
