package dev.myair.claude

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.Shell32Util
import com.sun.jna.platform.win32.WinNT.HANDLE
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import kotlin.streams.asSequence
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The processes that have a session without the live registry saying so: `claude` deletes its entry about a second before it
 * exits, and writes it a while after it started. Every start of a claude on a session goes through [free].
 *
 * Which session a process has is known from the last registry entry seen of it ([tell]), else from its command line, which
 * [running] reads: that also knows the processes from before this IDE started, but not a `/clear` or `/resume` in them.
 */
class SessionProcesses(private val running: () -> Map<ProcessHandle, String> = { commandLineSessions(setOf("claude.exe", "node.exe")) }) {
    // A handle is equal only to one of the same process, not of a later one with its pid.
    private val told = ConcurrentHashMap<ProcessHandle, Told>()

    private class Told(val session: String?)

    /** The registry says that process [pid] has [session], or null when it only shows the session of a job. */
    fun tell(pid: Long, session: String?) {
        ProcessHandle.of(pid).ifPresent { told[it] = Told(session) }
    }

    /** A process that still runs and had [session] last. Asks the operating system, so not for the EDT. */
    fun of(session: String): Long? {
        told.keys.removeIf { !it.isAlive }
        return (told.entries.firstOrNull { it.value.session == session }?.key ?: running().entries.firstOrNull { (process, own) -> own == session && !told.containsKey(process) && process.isAlive }?.key)?.pid()
    }

    /**
     * Returns once nobody has [session], with null, or somebody is registered with it as [live] reads it, with that entry.
     * Throws when a process without an entry still runs after [limit]; it is left alone.
     */
    suspend fun free(session: String, limit: Duration = END_LIMIT, live: () -> LiveSession?): LiveSession? {
        val began = TimeSource.Monotonic.markNow()
        while (true) {
            // In this order: a process that registers between the two is still found by the second.
            live()?.let { return it }
            val pid = of(session) ?: return null
            check(began.elapsedNow() < limit) { "Process $pid (claude) still has this session, and two must not run it. Nothing was started; try again once that process has ended." }
            delay(LOOK_EVERY)
        }
    }

    companion object {
        val shared = SessionProcesses()
        private val END_LIMIT = 20.seconds
        private val LOOK_EVERY = 100.milliseconds
    }
}

private val SESSION_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** The session a `claude` started with [command], its name included, begins with; null when the command names none. */
internal fun sessionOf(command: List<String>): String? {
    val args = command.drop(1).takeWhile { it != "--" }
    // Holds the terminal of a job, whose own process is a child of it.
    if (args.firstOrNull() == "--bg-pty-host") return null
    fun value(vararg flags: String) = args.withIndex().firstNotNullOfOrNull { (i, arg) ->
        if (arg in flags) args.getOrNull(i + 1) else flags.firstNotNullOfOrNull { flag -> arg.takeIf { it.startsWith("$flag=") }?.substringAfter('=') }
    }
    val named = value("--session-id") ?: if ("--fork-session" in args) null else value("--resume", "-r")
    // The daemon resumes a transcript by its path.
    return named?.substringAfterLast('\\')?.substringAfterLast('/')?.removeSuffix(".jsonl")?.takeIf(SESSION_ID::matches)
}

/** The running processes of the [executables] whose command line names a session. One of another user cannot be read and is left out. */
internal fun commandLineSessions(executables: Set<String>): Map<ProcessHandle, String> = ProcessHandle.allProcesses().asSequence()
    .filter { process -> process.info().command().orElse("").substringAfterLast('\\').lowercase() in executables }
    .mapNotNull { process -> commandLine(process.pid())?.let { sessionOf(Shell32Util.CommandLineToArgv(it).toList()) }?.let { process to it } }
    .toMap()

@Suppress("FunctionName")
private interface NtDll : StdCallLibrary {
    fun NtQueryInformationProcess(process: HANDLE, kind: Int, into: Pointer, size: Int, needed: IntByReference): Int
}

private val ntDll by lazy { Native.load("ntdll", NtDll::class.java) }

/** Java tells no command line on Windows. Null when the process is gone or may not be asked. */
private fun commandLine(pid: Long): String? {
    val process = Kernel32.INSTANCE.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid.toInt()) ?: return null
    try {
        // A command line has at most 32767 characters; before it stands a UNICODE_STRING, which points at it.
        val into = Memory(65_536 + 64)
        if (ntDll.NtQueryInformationProcess(process, PROCESS_COMMAND_LINE, into, into.size().toInt(), IntByReference()) != 0) return null
        val bytes = into.getShort(0).toInt() and 0xFFFF
        if (bytes == 0) return null
        return String(into.getPointer(Native.POINTER_SIZE.toLong()).getByteArray(0, bytes), Charsets.UTF_16LE)
    } finally {
        Kernel32.INSTANCE.CloseHandle(process)
    }
}

private const val PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
private const val PROCESS_COMMAND_LINE = 60
