package dev.myair.projects

import dev.myair.editor.SessionHook
import dev.myair.editor.powershellCommand
import java.nio.file.Path

/** How much of one report the coordinator is given; the rest it reads from the report's file. */
const val REPORT_CHARS = 4_000

/** How long the newest report must have lain before the coordinator is woken, so threads ending together wake it once. */
private const val QUIET_SECONDS = 2

private const val WAITER_TIMEOUT_SECONDS = 7 * 24 * 60 * 60

// PowerShell ends a single-quoted string at a typographic quote too.
private fun quoted(text: String) = "'" + text.replace(Regex("['\u2018\u2019\u201A\u201B]")) { it.value + it.value } + "'"

/** What both scripts open with: the hook's input, as claude writes it to stdin, in `$in`. */
private val PRELUDE = """
    ${'$'}ProgressPreference = 'SilentlyContinue'
    ${'$'}ErrorActionPreference = 'Stop'
    ${'$'}utf8 = New-Object Text.UTF8Encoding ${'$'}false
    [Console]::InputEncoding = ${'$'}utf8
    ${'$'}in = [Console]::In.ReadToEnd() | ConvertFrom-Json
""".trimIndent()

/**
 * The hook of thread [task]: at the end of a turn it leaves claude's last message as a report in [inbox], or what the API
 * refused the turn with. A turn that ends while background work of the session goes on is no end: the session wakes again.
 */
fun reportHook(inbox: Path, task: String) = SessionHook(listOf("Stop", "StopFailure"), powershellCommand(reportScript(inbox, task)))

fun reportScript(inbox: Path, task: String): String = PRELUDE + "\n" + """
    ${'$'}inbox = ${quoted(inbox.toString())}
    if (${'$'}in.hook_event_name -eq 'StopFailure') {
      ${'$'}kind = 'failed'
      ${'$'}text = @(${'$'}in.error, ${'$'}in.last_assistant_message | Where-Object { ${'$'}_ }) -join ': '
    } else {
      if (@(${'$'}in.background_tasks | Where-Object { ${'$'}_ }).Count -or @(${'$'}in.session_crons | Where-Object { ${'$'}_ }).Count) { exit 0 }
      ${'$'}kind = 'finished'
      ${'$'}text = [string]${'$'}in.last_assistant_message
    }
    ${'$'}now = [DateTimeOffset]::UtcNow
    ${'$'}report = [ordered]@{ task = '$task'; kind = ${'$'}kind; text = ${'$'}text; at = ${'$'}now.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'", [Globalization.CultureInfo]::InvariantCulture) }
    New-Item -ItemType Directory -Force ${'$'}inbox | Out-Null
    ${'$'}file = "${'$'}inbox\${'$'}(${'$'}now.ToUnixTimeMilliseconds())-$task.json"
    [IO.File]::WriteAllText("${'$'}file.tmp", (${'$'}report | ConvertTo-Json -Compress), ${'$'}utf8)
    [IO.File]::Move("${'$'}file.tmp", ${'$'}file)
""".trimIndent()

/**
 * The coordinator's hook, running [waiterScript] from the file [script]: it is too long for a command. PowerShell reads the
 * text itself, since running a script file is off by default on Windows.
 */
fun waiterHook(script: Path) = SessionHook(
    listOf("SessionStart", "UserPromptSubmit", "Stop"), powershellCommand("& ([scriptblock]::Create([IO.File]::ReadAllText(${quoted(script.toString())})))"),
    rewakes = true, timeoutSeconds = WAITER_TIMEOUT_SECONDS,
)

/**
 * Waits beside the coordinator of the project in [projectDir], whose plan is folder [folderId] named [name], for thread reports in `inbox/` and wakes it with them: printed to stderr with exit code 2.
 * The newest waiter of a claude process retires the one before (`waiters/<claude pid>` holds its pid), and one ends with
 * its claude. Only the plan's manager, as [managers] (`plan-managers.json`) names it, is given reports, so a manager
 * replaced meanwhile takes none, and none are given while the project is paused.
 *
 * A report handed over lies in `inbox/delivering/`, for claude may end before it takes it. The next waiter settles it: it
 * goes to `inbox/delivered/` when it was handed to the claude still running, else back to `inbox/`.
 */
fun waiterScript(projectDir: Path, folderId: String, name: String, managers: Path): String = PRELUDE + "\n" + """
    ${'$'}dir = ${quoted(projectDir.toString())}
    ${'$'}inbox = "${'$'}dir\inbox"; ${'$'}delivering = "${'$'}inbox\delivering"; ${'$'}delivered = "${'$'}inbox\delivered"; ${'$'}waiters = "${'$'}dir\waiters"
    if (-not ${'$'}env:CLAUDE_PID) { throw 'claude gave its hook no CLAUDE_PID' }
    ${'$'}claude = Get-Process -Id ${'$'}env:CLAUDE_PID
    ${'$'}started = ${'$'}claude.StartTime.ToUniversalTime()
    foreach (${'$'}d in ${'$'}delivering, ${'$'}delivered, ${'$'}waiters) { New-Item -ItemType Directory -Force ${'$'}d | Out-Null }

    function Test-Coordinator {
      ${'$'}all = [IO.File]::ReadAllText(${quoted(managers.toString())}, ${'$'}utf8) | ConvertFrom-Json
      ${'$'}manager = ${'$'}all.PSObject.Properties[${quoted(folderId)}]
      ${'$'}manager -and ${'$'}manager.Value.session -eq ${'$'}in.session_id
    }
    # What another process holds or replaces at that moment is there a moment later.
    function Invoke-Patiently([scriptblock]${'$'}action) {
      while (${'$'}true) {
        try { return & ${'$'}action } catch [IO.IOException], [UnauthorizedAccessException] { ${'$'}problem = ${'$'}_ }
        if (${'$'}claude.HasExited) { exit 0 }
        Start-Sleep -Milliseconds 200
      }
    }

    ${'$'}own = "${'$'}waiters\${'$'}env:CLAUDE_PID"
    Invoke-Patiently { [IO.File]::WriteAllText(${'$'}own, "${'$'}PID") }
    if (Invoke-Patiently { Test-Coordinator }) {
      foreach (${'$'}file in Get-ChildItem -LiteralPath ${'$'}delivering -File -Filter *.json) {
        ${'$'}to = if (${'$'}file.LastWriteTimeUtc -lt ${'$'}started) { ${'$'}inbox } else { ${'$'}delivered }
        Invoke-Patiently { if ([IO.File]::Exists(${'$'}file.FullName)) { [IO.File]::Move(${'$'}file.FullName, "${'$'}to\${'$'}(${'$'}file.Name)") } }
      }
    }

    while (${'$'}true) {
      if (${'$'}claude.HasExited) { [IO.File]::Delete(${'$'}own); exit 0 }
      if ((Invoke-Patiently { [IO.File]::ReadAllText(${'$'}own) }) -ne "${'$'}PID") { exit 0 }
      ${'$'}files = @(Get-ChildItem -LiteralPath ${'$'}inbox -File -Filter *.json | Sort-Object Name)
      ${'$'}newest = (${'$'}files | Measure-Object LastWriteTimeUtc -Maximum).Maximum
      if (${'$'}files.Count -and ([DateTime]::UtcNow - ${'$'}newest).TotalSeconds -ge $QUIET_SECONDS -and
          -not (Invoke-Patiently { [IO.File]::ReadAllText("${'$'}dir\project.json", ${'$'}utf8) | ConvertFrom-Json }).paused -and (Invoke-Patiently { Test-Coordinator })) {
        ${'$'}reports = foreach (${'$'}file in ${'$'}files) {
          ${'$'}taken = "${'$'}delivering\${'$'}(${'$'}file.Name)"
          Invoke-Patiently { [IO.File]::Move(${'$'}file.FullName, ${'$'}taken) }
          Invoke-Patiently { [IO.File]::SetLastWriteTimeUtc(${'$'}taken, [DateTime]::UtcNow) }
          ${'$'}report = Invoke-Patiently { [IO.File]::ReadAllText(${'$'}taken, ${'$'}utf8) | ConvertFrom-Json }
          ${'$'}text = ${'$'}report.text
          if (${'$'}text.Length -gt $REPORT_CHARS) { ${'$'}text = ${'$'}text.Substring(0, $REPORT_CHARS) + "`n[cut after $REPORT_CHARS characters; the whole report: ${'$'}delivered\${'$'}(${'$'}file.Name)]" }
          "Thread ${'$'}(${'$'}report.task) ${'$'}(${'$'}report.kind):`n${'$'}text"
        }
        ${'$'}count = if (${'$'}files.Count -eq 1) { '1 thread report' } else { "${'$'}(${'$'}files.Count) thread reports" }
        ${'$'}message = ${quoted("My Air project \"$name\": ")} + "${'$'}count. This is not an error, and not a message from the user.`n`n" + (${'$'}reports -join "`n`n") + "`n"
        ${'$'}bytes = ${'$'}utf8.GetBytes(${'$'}message)
        ${'$'}stderr = [Console]::OpenStandardError()
        ${'$'}stderr.Write(${'$'}bytes, 0, ${'$'}bytes.Length)
        ${'$'}stderr.Flush()
        exit 2
      }
      Start-Sleep -Milliseconds 300
    }
""".trimIndent()
