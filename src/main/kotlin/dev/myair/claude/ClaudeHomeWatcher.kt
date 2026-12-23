package dev.myair.claude

import java.io.Closeable
import java.nio.file.AccessDeniedException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchKey
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Watches [dirs] (not their subdirectories), every directory of [projectsDirs] and each `<encoded-cwd>/` in them, and
 * calls [onChange] on its own thread once a burst of writes settles: [quiet] after the last event, but no later than [maxWait] after the first, so a session
 * that keeps writing still refreshes. Air uses the same 500/700 ms.
 */
class ClaudeHomeWatcher(
    dirs: List<Path>,
    private val projectsDirs: List<Path>,
    private val quiet: Duration = 500.milliseconds,
    private val maxWait: Duration = 700.milliseconds,
    private val onError: (Throwable) -> Unit = {},
    private val onChange: () -> Unit,
) : Closeable {
    private val service = FileSystems.getDefault().newWatchService()
    private val rootDirs = dirs.toSet()
    private val keys = HashMap<Path, WatchKey>()

    init {
        try {
            dirs.forEach(::register)
            projectsDirs.forEach { projects ->
                register(projects)
                projects.listDirectoryEntries().filter { it.isDirectory() }.forEach(::registerChild)
            }
        } catch (e: Throwable) {
            service.close()
            throw e
        }
    }

    private val worker = thread(isDaemon = true, name = "Claude home watcher") {
        try {
            while (true) {
                val first = service.take()
                handleSafely(first)
                val deadline = System.nanoTime() + maxWait.inWholeNanoseconds
                while (true) {
                    val left = deadline - System.nanoTime()
                    if (left <= 0) break
                    handleSafely(service.poll(minOf(quiet.inWholeNanoseconds, left), TimeUnit.NANOSECONDS) ?: break)
                }
                try {
                    onChange()
                } catch (e: ClosedWatchServiceException) {
                    throw e
                } catch (e: Throwable) {
                    onError(e)
                }
            }
        } catch (_: ClosedWatchServiceException) {
            // close() ends the loop.
        }
    }

    private fun handleSafely(key: WatchKey) {
        try {
            handle(key)
        } catch (e: ClosedWatchServiceException) {
            throw e
        } catch (e: Throwable) {
            onError(e)
        }
    }

    private fun register(dir: Path) {
        // Always register directly: on Windows an existing directory returns the same WatchKey, while a renamed/recreated
        // directory gets a new WatchKey for its new NTFS FileKey even if an OVERFLOW dropped ENTRY_DELETE.
        val key = dir.register(service, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
        val previous = keys.put(dir, key)
        if (previous != null && previous !== key) previous.cancel()
    }

    /** Registers a newly seen child directory, ignoring one that vanished or became unreadable before we could watch it. */
    private fun registerChild(dir: Path) {
        try {
            register(dir)
        } catch (_: NoSuchFileException) {
            // Directory disappeared between event and registration.
        } catch (_: AccessDeniedException) {
            // Transiently inaccessible directory.
        }
    }

    /** A new project directory gets its own watch; its first transcript may predate that, but the burst refreshes anyway. */
    private fun handle(key: WatchKey) {
        val dir = key.watchable() as Path
        try {
            var overflow = false
            for (event in key.pollEvents()) {
                if (event.kind() == OVERFLOW) {
                    overflow = true
                    continue
                }
                val child = dir.resolve(event.context() as? Path ?: continue)
                if (dir in projectsDirs) {
                    // Cancel stale key on delete so a quickly recreated directory of the same path gets a fresh watch.
                    if (event.kind() == ENTRY_DELETE) keys.remove(child)?.cancel()
                    else if (event.kind() == ENTRY_CREATE && child.isDirectory()) registerChild(child)
                }
            }
            if (overflow && dir in projectsDirs) {
                val entries = try {
                    dir.listDirectoryEntries()
                } catch (e: Throwable) {
                    onError(e)
                    emptyList()
                }
                entries.filter { it.isDirectory() }.forEach(::registerChild)
            }
        } finally {
            if (!key.reset()) {
                val removed = keys.remove(dir, key)
                if (removed && (dir in rootDirs || dir in projectsDirs)) {
                    onError(IllegalStateException("Watched directory key invalidated: $dir"))
                }
            }
        }
    }

    override fun close() {
        service.close()
        worker.join()
    }
}
