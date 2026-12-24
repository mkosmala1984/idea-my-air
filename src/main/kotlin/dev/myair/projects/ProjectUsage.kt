package dev.myair.projects

import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionUsage
import dev.myair.claude.estimateCostUsd
import dev.myair.claude.formatTokens
import dev.myair.claude.formatUsd
import dev.myair.claude.subagentTokens

/**
 * What [sessions] sessions used together. [tokens] counts their main conversations, cache reads included; [subagents] is
 * what their background agents and workflows reported, which is no part of it. [costUsd]: null when the price of a model is unknown.
 */
data class ProjectUsage(val sessions: Int, val input: Long, val cacheWrite: Long, val cacheRead: Long, val output: Long, val subagents: Long, val costUsd: Double?) {
    val tokens get() = input + cacheWrite + cacheRead + output

    /** `81.7M tokens · ~$61.20`. */
    val summary get() = listOfNotNull("${formatTokens(tokens)} tokens", costUsd?.let(::formatUsd)).joinToString(" · ")

    /** The parts of [summary], a line each. */
    val details get() = listOfNotNull(
        "$sessions session${if (sessions == 1) "" else "s"}",
        "Input ${formatTokens(input)}",
        "Output ${formatTokens(output)}",
        "Cache read ${formatTokens(cacheRead)}",
        "Cache write ${formatTokens(cacheWrite)}",
        "Background agents ${formatTokens(subagents)}, not in the total".takeIf { subagents > 0 },
        "The cost is what the API would charge".takeIf { costUsd != null },
    )
}

/** The ids of the sessions of a project: the [coordinator], those of its [threads], those [filed] in its folder and those that name one of its [tasks]. */
fun projectSessions(coordinator: String?, threads: List<ThreadRow>, filed: List<String>, tasks: List<ClaudeSession>): Set<String> =
    (listOfNotNull(coordinator) + threads.mapNotNull { it.view.record.session } + filed + tasks.map { it.id }).toSet()

/** What [sessions] used together; null before any of them got a reply. */
fun usageOf(sessions: List<ClaudeSession>): ProjectUsage? {
    val used = sessions.mapNotNull { session -> session.usage?.takeIf { it.apiCalls > 0 }?.let { session to it } }
    if (used.isEmpty()) return null
    fun sum(part: (SessionUsage) -> Long) = used.sumOf { (_, usage) -> part(usage) }
    val costs = used.map { (session, usage) -> estimateCostUsd(session.model, usage) }
    return ProjectUsage(
        used.size, sum { it.inputTokens }, sum { it.cacheCreationTokens }, sum { it.cacheReadTokens }, sum { it.outputTokens },
        used.sumOf { (session, _) -> subagentTokens(session) }, costs.filterNotNull().takeIf { it.size == costs.size }?.sum(),
    )
}
