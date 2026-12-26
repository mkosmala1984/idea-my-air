package dev.myair.sessionview

import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import dev.myair.store.OnProblem
import java.nio.file.Files
import java.nio.file.Path

/**
 * The [thread] of the transcript [file] while another process writes to it. claude writes whole answers and tool calls, so
 * they come one by one rather than word by word. Not thread-safe.
 */
internal class TranscriptFollower(val file: Path, private val onProblem: OnProblem) {
    var thread = SessionThread(onProblem)
        private set

    /** Where the lines read so far end; null before the first look. */
    private var position: Long? = null

    /**
     * What was written since the last call. [idle]: the process works on nothing; the turn ends with the first look after
     * that which finds nothing new, as the last lines may come a moment after claude says it is idle.
     */
    fun read(idle: Boolean): List<ThreadChange> {
        val from = position ?: return anew(idle)
        val size = Files.size(file)
        if (size < from) return anew(idle)
        val lines = ArrayList<String>()
        if (size > from) position = ClaudeSessionScanner.forEachCompleteLine(file, from, lines::add)
        if (lines.isEmpty()) return if (idle) thread.rest() else emptyList()
        // A message may have been sent after going back in the terminal, which leaves turns shown here behind.
        if (lines.any(::mayRewind) && leftBehind()) return anew(idle = false)
        return lines.flatMap { thread.written(it, file) }
    }

    private fun anew(idle: Boolean): List<ThreadChange> {
        val shown = position != null
        thread = SessionThread(onProblem)
        position = thread.follow(file)
        // What was written long ago is not shown as work for a moment.
        if (idle) thread.rest()
        return if (shown || thread.turns.isNotEmpty()) listOf(ThreadChange.Reset(thread.turns)) else emptyList()
    }

    private fun mayRewind(line: String): Boolean = ("\"rewound\":true" in line || "\"parentUuid\"" in line) &&
        // SessionThread reads the line too and reports one it cannot read.
        runCatching { JsonParser.parseString(line).asJsonObject.let { it.flag("rewound") || opensTurn(it) } }.getOrDefault(false)

    private fun leftBehind(): Boolean {
        val shown = thread.turns.flatMap { thread.messagesOf(it.id) }
        val gone = rewoundLines(file, onProblem)
        return shown.any { it in gone }
    }
}
