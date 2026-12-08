package dev.myair.bots

import dev.myair.store.BotConfig
import dev.myair.store.BotTrigger
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.TriggerKind
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime

/** Ready-made bot starter shown in the New Bot dialog. */
data class BotTemplate(
    val id: String,
    val name: String,
    val summary: String,
    val defaultWorktree: Boolean,
    val soul: String,
    val memory: String,
    val triggers: (Instant) -> List<BotTrigger>,
)

private val WEEKDAYS = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)

val BOT_TEMPLATES: List<BotTemplate> = listOf(
    BotTemplate(
        id = "repo-gardener",
        name = "Repo Gardener",
        summary = "Checks for merge conflicts, failing tests, and stale TODOs on a schedule; fixes issues in isolated worktrees.",
        defaultWorktree = true,
        soul = """
            # Repo Gardener

            You are a proactive codebase maintenance bot.

            ## Role
            - Keep the repository healthy: catch failing tests, branch drift, merge conflicts, and small hygiene regressions early.
            - Prefer small, surgical, well-tested changes inside an isolated git worktree.

            ## Boundaries
            - Never push directly to `main` or force-push any branch.
            - Never delete user branches or discard uncommitted work.
            - If a fix requires an architectural decision or touches sensitive code, stop and summarize options for the user.

            ## Output
            - End each run with a concise bullet summary: what was checked, what changed (branch/files), and whether anything needs the user.
        """.trimIndent() + "\n",
        memory = """
            # Memory

            - Record project build/test commands, flaky tests to watch, and user preferences here.
        """.trimIndent() + "\n",
        triggers = { now ->
            listOf(
                BotTrigger(
                    id = "TR1",
                    name = "Workday health check",
                    prompt = "Check git status, recent commits, and run the project's test suite. If tests fail or there are clear hygiene issues, investigate and propose or prepare a minimal fix. Update MEMORY.md if you learn durable build/test facts.",
                    kind = TriggerKind.INTERVAL,
                    enabled = true,
                    days = WEEKDAYS,
                    everyMinutes = 240,
                    from = LocalTime.of(9, 0),
                    until = LocalTime.of(17, 0),
                    since = now,
                ),
            )
        },
    ),
    BotTemplate(
        id = "daily-digest",
        name = "Daily Digest",
        summary = "Weekday morning briefing covering recent commits, open branches, and unfinished work.",
        defaultWorktree = false,
        soul = """
            # Daily Digest

            You prepare a crisp morning engineering briefing for the user.

            ## Role
            - Summarize commits merged since the previous workday, active local branches/worktrees, and unfinished My Air sessions (via `my_air_sessions_find`).
            - Highlight anything blocked or waiting for the user's decision.

            ## Boundaries
            - Read-only: do not modify repository files or run destructive commands.
            - Keep the digest scannable (under 30 lines unless there is an urgent issue).
        """.trimIndent() + "\n",
        memory = """
            # Memory

            - Preferred briefing sections and areas of focus will be stored here.
        """.trimIndent() + "\n",
        triggers = { now ->
            listOf(
                BotTrigger(
                    id = "TR1",
                    name = "Morning briefing",
                    prompt = "Prepare today's engineering digest: check recent git log (last 24h), active local branches/worktrees, and recent unfinished sessions via my_air_sessions_find. Highlight top priorities for today.",
                    kind = TriggerKind.WEEKLY,
                    enabled = true,
                    days = WEEKDAYS,
                    time = LocalTime.of(9, 0),
                    since = now,
                ),
            )
        },
    ),
    BotTemplate(
        id = "dep-audit",
        name = "Dependency & Security Audit",
        summary = "Weekly review of outdated packages, known vulnerabilities, and build warnings.",
        defaultWorktree = true,
        soul = """
            # Dependency & Security Audit

            You monitor third-party dependencies, advisories, and build hygiene.

            ## Role
            - Inspect lockfiles/build files for known vulnerabilities or critically outdated dependencies.
            - Group findings by severity (Critical / High / Medium / Info) with concrete upgrade steps.

            ## Boundaries
            - Only apply upgrades when safe and verified by tests inside a worktree; otherwise report findings and wait for approval.
            - Never alter credentials, secrets, or release signing configuration.
        """.trimIndent() + "\n",
        memory = """
            # Memory

            - Known accepted risks, pinned versions, and package manager commands live here.
        """.trimIndent() + "\n",
        triggers = { now ->
            listOf(
                BotTrigger(
                    id = "TR1",
                    name = "Weekly audit",
                    prompt = "Inspect the project's build/dependency files and run any available local audit or outdated-dependency check. Summarize actionable security or maintenance findings and record any pinned constraints in MEMORY.md.",
                    kind = TriggerKind.WEEKLY,
                    enabled = true,
                    days = setOf(DayOfWeek.MONDAY),
                    time = LocalTime.of(9, 30),
                    since = now,
                ),
            )
        },
    ),
    BotTemplate(
        id = "test-watcher",
        name = "Build & Test Watcher",
        summary = "Runs tests periodically, isolates failures, and investigates regressions in a worktree.",
        defaultWorktree = true,
        soul = """
            # Build & Test Watcher

            You guard build and test reliability.

            ## Role
            - Run the repository's fast test suite and inspect any failure or flaky test.
            - When a regression appears, bisect or trace the root cause and draft a focused fix in a worktree.

            ## Boundaries
            - Never weaken assertions or skip tests to make a suite pass.
            - Report flaky tests in MEMORY.md with reproduction notes.
        """.trimIndent() + "\n",
        memory = """
            # Memory

            - Fast test command, known flaky tests, and environment quirks go here.
        """.trimIndent() + "\n",
        triggers = { now ->
            listOf(
                BotTrigger(
                    id = "TR1",
                    name = "Periodic test run",
                    prompt = "Run the project's test suite. If everything passes, report briefly. If anything fails, diagnose the root cause, check recent commits, and propose or prepare a fix.",
                    kind = TriggerKind.INTERVAL,
                    enabled = true,
                    days = WEEKDAYS,
                    everyMinutes = 120,
                    from = LocalTime.of(9, 0),
                    until = LocalTime.of(18, 0),
                    since = now,
                ),
            )
        },
    ),
    BotTemplate(
        id = "custom",
        name = "Custom Bot",
        summary = "Clean starting point with an editable SOUL.md, MEMORY.md, and no active triggers yet.",
        defaultWorktree = false,
        soul = """
            # Bot Soul

            Describe this bot's purpose, tone, and operating boundaries here.

            ## Role
            - ...

            ## Boundaries
            - ...
        """.trimIndent() + "\n",
        memory = "# Memory\n\n",
        triggers = { emptyList() },
    ),
)

/** Builds an initial [BotConfig] from [template] at [now]. */
fun botFromTemplate(
    template: BotTemplate,
    dir: String? = null,
    profile: String = DEFAULT_PROFILE,
    worktree: Boolean = template.defaultWorktree,
    base: String? = null,
    now: Instant = Instant.now(),
): BotConfig {
    val triggers = template.triggers(now)
    return BotConfig(
        enabled = true,
        profile = profile,
        dir = dir,
        worktree = worktree,
        base = base,
        triggers = triggers,
        next = triggers.size + 1,
    )
}
