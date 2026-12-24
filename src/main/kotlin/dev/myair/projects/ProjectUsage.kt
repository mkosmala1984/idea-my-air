package dev.myair.projects

import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionUsage
import dev.myair.claude.formatTokens
import dev.myair.claude.subagentTokens

/**
 * What [sessions] sessions used together. [tokens] counts their main conversations, cache reads included; [subagents] is
 * what their background agents and workflows reported, which is no part of it.
 */
data class ProjectUsage(val sessions: Int, val input: Long, val cacheWrite: Long, val cacheRead: Long, val output: Long, val subagents: Long) {
    val tokens get() = input + cacheWrite + cacheRead + output

    /** `81.7M tokens`. */
    val summary get() = "${formatTokens(tokens)} tokens"

    /** The parts of [summary], a line each. */
    val details get() = listOfNotNull(
        "$sessions session${if (sessions == 1) "" else "s"}",
        "Input ${formatTokens(input)}",
        "Output ${formatTokens(output)}",
        "Cache read ${formatTokens(cacheRead)}",
        "Cache write ${formatTokens(cacheWrite)}",
        "Background agents ${formatTokens(subagents)}, not in the total".takeIf { subagents > 0 },
    )
}

/** The ids of the sessions of a project: the [coordinator], those of its [threads], those [filed] in its folder and those that name one of its [tasks]. */
fun projectSessions(coordinator: String?, threads: List<ThreadRow>, filed: List<String>, tasks: List<ClaudeSession>): Set<String> =
    (listOfNotNull(coordinator) + threads.mapNotNull { it.view.record.session } + filed + tasks.map { it.id }).toSet()

/** What [sessions] used together; null before any of them got a reply. */
fun usageOf(sessions: List<ClaudeSession>): ProjectUsage? {
    val used = sessions.filter { (it.usage?.apiCalls ?: 0) > 0 }
    if (used.isEmpty()) return null
    fun sum(part: (SessionUsage) -> Long) = used.sumOf { part(checkNotNull(it.usage)) }
    return ProjectUsage(
        used.size, sum { it.inputTokens }, sum { it.cacheCreationTokens }, sum { it.cacheReadTokens }, sum { it.outputTokens },
        used.sumOf(::subagentTokens),
    )
}
