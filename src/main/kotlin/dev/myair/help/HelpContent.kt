package dev.myair.help

/** Top-level group shown in the My Air Help navigation sidebar. */
enum class HelpCategory(val label: String) {
    GETTING_STARTED("Getting Started"),
    SESSIONS("Sessions & Tabs"),
    TOOL_WINDOWS("Tool Windows"),
    LAUNCHING("Launching & Profiles"),
    GIT_WORKTREES("Git & Worktrees"),
    WORKSPACES("Dashboard, Plans, Review, Canvas"),
    AUTOMATION("Bots & Schedule"),
    INTEGRATIONS("Integrations & Remote"),
    REFERENCE("Settings & Shortcuts"),
}

/** One browsable topic inside the My Air Help tab. */
data class HelpTopic(
    val id: String,
    val category: HelpCategory,
    val title: String,
    val summary: String,
    val keywords: List<String>,
    val bodyHtml: String,
    val actionLink: HelpQuickAction? = null,
)

/** Optional button shown at the top of a topic to jump straight to the matching IDE surface. */
enum class HelpQuickAction(val label: String) {
    OPEN_SETTINGS("Open Settings › Tools › My Air"),
    OPEN_DASHBOARD("Open Sessions Dashboard"),
    OPEN_WORKTREES("Open Worktrees Manager"),
    OPEN_SCHEDULED("Open Scheduled Tasks"),
}

/** Theme palette injected into the help page HTML. */
data class HelpColors(
    val background: String,
    val foreground: String,
    val muted: String,
    val accent: String,
    val cardBg: String,
    val border: String,
    val codeBg: String,
    val tableHeaderBg: String,
)

val HELP_TOPICS: List<HelpTopic> = listOf(
    // --- 1. Getting Started ---
    HelpTopic(
        id = "overview",
        category = HelpCategory.GETTING_STARTED,
        title = "My Air Overview",
        summary = "How the plugin works, where session state comes from, and requirements.",
        keywords = listOf("start", "getting started", "requirements", "claude", "overview", "install", "architecture"),
        bodyHtml = """
            <p><strong>My Air</strong> is an IntelliJ IDEA plugin that brings <strong>Claude Code</strong> sessions into the IDE. It lets you browse all sessions, open and resume them in editor tabs, track their live status, and jump straight to wherever a session already runs — across windows and IDE instances.</p>
            <h2>Core Principle</h2>
            <ul>
              <li>All session state comes strictly from files written by <code>claude</code> under <code>~/.claude</code> (transcripts in <code>projects/&lt;cwd&gt;/&lt;sessionId&gt;.jsonl</code> and the live registry in <code>sessions/&lt;pid&gt;.json</code>).</li>
              <li>The plugin never queries a running process for its state, so it sees sessions started anywhere — this IDE, another IDE, an external terminal, or Claude Desktop.</li>
              <li>All cross-IDE state (folder structure, pins, presets, profiles, history, bots, plans, Claude projects, reviews, canvases) is written atomically under <code>~/.my-air/</code>.</li>
            </ul>
            <h2>Beyond Single Sessions</h2>
            <p>A folder can hold a <strong>plan</strong> with its manager session, a <strong>Claude project</strong> whose coordinator runs several background sessions at once, a <strong>review</strong>, a <strong>canvas</strong> or a <strong>bot</strong>; each has its topic here.</p>
            <h2>Requirements</h2>
            <ul>
              <li><strong>IntelliJ IDEA 2026.3+</strong> (build 263+) with the <code>Terminal</code> plugin enabled.</li>
              <li><strong>Claude Code</strong> installed and available on <code>PATH</code>.</li>
              <li>Optional: bundled <strong>MCP Server</strong> plugin (for <code>my_air_*</code> agent tools) and <strong>Branch Diff</strong> (<code>dev.kosmala.branch-diff-tree</code>).</li>
              <li>Optional: <code>.NET 10</code> for the Windows taskbar widget (<code>taskbar/</code>) and <code>plannotator</code> on <code>PATH</code> for browser diff reviews.</li>
            </ul>
            <div class="tip"><strong>Tip:</strong> Use the search box on the left to filter topics by any keyword (for example <code>worktree</code>, <code>mcp</code>, <code>pwa</code>, <code>haiku</code>, or <code>bot</code>).</div>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_SETTINGS,
    ),
    HelpTopic(
        id = "storage-files",
        category = HelpCategory.GETTING_STARTED,
        title = "Files & Data in ~/.my-air/",
        summary = "Complete map of files shared across IDE instances.",
        keywords = listOf("files", "data", "my-air", "storage", "json", "history", "cache", "search.db"),
        bodyHtml = """
            <p>The plugin stores its shared state under <code>~/.my-air/</code> in your home directory. Every write is atomic so multiple IDE windows and the taskbar widget never corrupt each other's files.</p>
            <table>
              <tr><th>Path</th><th>Contents</th></tr>
              <tr><td><code>ides/&lt;pid&gt;.json</code></td><td>Open session tabs for each running IDE instance.</td></tr>
              <tr><td><code>requests/&lt;pid&gt;/</code></td><td>Focus requests sent by other IDEs or the taskbar widget.</td></tr>
              <tr><td><code>pins.json</code></td><td>Pinned, dismissed, and settled sessions.</td></tr>
              <tr><td><code>structure.json</code>, <code>history/</code></td><td>Folder, plan, and task structure plus undo snapshots.</td></tr>
              <tr><td><code>presets.json</code></td><td>Saved session launch configurations (Session Configurations).</td></tr>
              <tr><td><code>profiles.json</code></td><td>Additional Claude Code profiles (<code>CLAUDE_CONFIG_DIR</code>).</td></tr>
              <tr><td><code>seen/&lt;id&gt;</code></td><td>Last-seen timestamps used to compute unread indicators.</td></tr>
              <tr><td><code>search.db</code></td><td>Full-text conversation index (SQLite FTS5).</td></tr>
              <tr><td><code>dashboard-git.json</code></td><td>Cached Git facts used by the Sessions Dashboard.</td></tr>
              <tr><td><code>analysis/&lt;sessionId&gt;.json</code></td><td>Haiku session analyses created from the dashboard.</td></tr>
              <tr><td><code>plan-managers.json</code></td><td>Mapping between plan folders and their manager sessions.</td></tr>
              <tr><td><code>projects/&lt;folderId&gt;/</code></td><td>Claude projects: settings, threads, their reports and the project's memory.</td></tr>
              <tr><td><code>reviews/&lt;folderId&gt;/review.json</code></td><td>Code review state, reviewer runs, and findings.</td></tr>
              <tr><td><code>canvases/&lt;folderId&gt;/canvas.json</code></td><td>OpenUI frames and state for visual Canvas folders.</td></tr>
              <tr><td><code>bots/&lt;folderId&gt;/</code></td><td>Bot configuration: <code>bot.json</code>, <code>SOUL.md</code>, <code>MEMORY.md</code>, <code>memory-history/</code>, <code>runs/</code>.</td></tr>
              <tr><td><code>scheduled-tasks.json</code>, <code>scheduled-runs/</code></td><td>Scheduled task definitions and run history.</td></tr>
              <tr><td><code>taskbar/board.json</code></td><td>Session board read by the Windows taskbar widget.</td></tr>
              <tr><td><code>images/</code></td><td>Images pasted into the prompt composer (pruned after 30 days).</td></tr>
              <tr><td><code>prompts/</code>, <code>messages/</code>, <code>hooks/</code></td><td>Temporary prompt files, long pasted messages, and <code>brief-reminder.json</code>.</td></tr>
              <tr><td><code>scan-cache-&lt;hash&gt;.json</code></td><td>Transcript scan offsets for fast incremental refreshes.</td></tr>
            </table>
        """.trimIndent(),
    ),

    // --- 2. Sessions & Tabs ---
    HelpTopic(
        id = "session-tabs",
        category = HelpCategory.SESSIONS,
        title = "Session Tabs & Lifecycle",
        summary = "How myair-session:// tabs, status icons, restore, and detached processes work.",
        keywords = listOf("tab", "status", "icon", "restore", "detach", "settle", "close", "resume"),
        bodyHtml = """
            <p>Each session opens as an editor tab (<code>myair-session://&lt;id&gt;?cwd=...&amp;project=...</code>) running <code>claude --resume &lt;id&gt;</code> or <code>claude --session-id &lt;id&gt;</code>.</p>
            <h2>Session View and Terminal</h2>
            <p>A session shows in the <strong>session view</strong>, which draws the conversation itself. <strong>Open in Terminal</strong> in the tab's header goes on with it in <code>claude</code>'s own terminal, and <strong>Open in Session View</strong> goes back. <strong>Open sessions in</strong> under <code>Settings › Tools › My Air</code> chooses what new and resumed sessions open as; a tab restored after a restart stays as it was. A new profile's sign-in tab opens in the terminal, as only the terminal can sign in.</p>
            <h2>Tab Icons &amp; Badges</h2>
            <ul>
              <li><strong>Session status</strong> — reflects current state: offline (no process), working (animated icon), needs input (amber), unread reply (blue).</li>
              <li><strong>Branch badge</strong> — displayed when the session runs in a worktree or outside its main project directory.</li>
              <li><strong>Other project</strong> — shows the owning project's icon and color when the session belongs to a different project than the current IDE window.</li>
            </ul>
            <h2>Restore After Restart</h2>
            <p>The IDE persists session tab URLs, order, splits, and pins across restarts. Restored tabs do not launch <code>claude</code> immediately — they wait until you first select them (checking that the profile exists, the working directory is valid, and the session is not already running elsewhere).</p>
            <h2>Closing &amp; Settling</h2>
            <ul>
              <li><strong>Keep sessions running after their tab closes</strong> (enabled by default) — closing a tab leaves its <code>claude</code> process running detached. It retires automatically after <strong>60 seconds of idle time</strong> once no background tasks remain.</li>
              <li><strong>Close and Settle</strong> (tab context menu) — closes the tab immediately, terminates the process (or runs <code>claude stop &lt;job&gt;</code> for background jobs), and marks the session settled.</li>
              <li>When closing a project or exiting the IDE, My Air prompts for confirmation if any session is working, waiting for input, or running background tasks.</li>
            </ul>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "replies-and-font",
        category = HelpCategory.SESSIONS,
        title = "Replies Panel & Terminal Font",
        summary = "Chronological assistant replies side panel, Codeshape mode, and live font controls.",
        keywords = listOf("replies", "panel", "alt+shift+r", "codeshape", "markdown", "font", "size", "width", "terminal"),
        bodyHtml = """
            <h2>Replies Panel (Show Replies Panel)</h2>
            <p>Shortcut: <code>Alt+Shift+R</code> (also in <code>Tools</code> and the tab context menu). Opens a side panel beside the session terminal showing all assistant replies chronologically.</p>
            <ul>
              <li>Can be docked on the <strong>left or right side</strong> of the terminal (side and split position are persisted).</li>
              <li>Includes <strong>live search with match highlighting</strong> and date/time chunk dividers.</li>
              <li>Supports three rendering modes: <strong>Markdown</strong>, <strong>Codeshape</strong> (indented prose with Jira key and repository branch highlighting), and <strong>Raw</strong>.</li>
              <li>Every reply offers one-click copy.</li>
            </ul>
            <h2>Terminal Font (Terminal Font...)</h2>
            <p>Available from the session tab header, the tab context menu, and the <code>Tools</code> menu. Adjusts live:</p>
            <ul>
              <li>font family (with search filtering),</li>
              <li>font size,</li>
              <li>line spacing and column spacing.</li>
            </ul>
            <h2>Terminal Width</h2>
            <p><strong>Session tab width</strong> in <code>Settings › Tools › My Air</code> limits the terminal column width and centers it inside wider tabs (<code>0</code> fills the tab).</p>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "attention-and-focus",
        category = HelpCategory.SESSIONS,
        title = "Attention Queue & Cross-IDE Focus",
        summary = "Cycling through sessions needing input and focusing tabs across IDE windows.",
        keywords = listOf("attention", "alt+shift+k", "next", "focus", "ide", "copy reference", "header"),
        bodyHtml = """
            <h2>Sessions Needing Your Attention</h2>
            <p>Sessions waiting for input (<code>NEEDS_INPUT</code>) or with an unread reply appear bold in the tree and highlighted on their tab and taskbar widget.</p>
            <ul>
              <li><strong>Next Claude Session Needing Me</strong> (<code>Alt+Shift+K</code>) — jumps to the next session needing input (longest waiting first), then unread replies. Pressing again cycles through the queue.</li>
            </ul>
            <h2>Open &amp; Focus Order</h2>
            <p>When opening a session, My Air checks in order:</p>
            <ol>
              <li>An existing tab in <strong>this IDE</strong> — focuses it.</li>
              <li>An existing tab in <strong>another IDE</strong> running My Air — sends a focus request through <code>~/.my-air/requests/</code> and brings that window forward.</li>
              <li>A managed <strong>plan</strong>, <strong>review</strong>, <strong>canvas</strong>, or <strong>bot</strong> — opens its dedicated tab.</li>
              <li>A running session in an external program (e.g. a standalone terminal) — warns before opening.</li>
              <li>Otherwise opens a new tab and resumes via <code>claude --resume</code>.</li>
            </ol>
            <p><strong>Focus Claude Session...</strong> (<code>Tools</code> menu) lists every session tab open across all IDE instances for instant switching.</p>
            <h2>Session Header Quick Actions</h2>
            <ul>
              <li><strong>Copy Session Reference</strong> — copies the session reference (ID + title).</li>
              <li><strong>Distill &amp; Continue</strong> — summarizes the session via Haiku and starts a fresh continuation session with clean context.</li>
              <li><strong>Turn into Plan...</strong> — promotes the session into the manager of a new plan folder.</li>
              <li><strong>New Session Here</strong> — starts a new session in the same directory/folder with a quick effort picker (<code>low</code>, <code>medium</code>, <code>high</code>).</li>
            </ul>
        """.trimIndent(),
    ),

    // --- 3. Tool Windows ---
    HelpTopic(
        id = "sessions-window",
        category = HelpCategory.TOOL_WINDOWS,
        title = "Claude Sessions Tool Window",
        summary = "Three view modes (Inbox, Folders, Projects), pins, filtering, and view options.",
        keywords = listOf("claude sessions", "inbox", "folders", "projects", "pinned", "view options", "workspaces", "drag and drop", "recent", "settle"),
        bodyHtml = """
            <p>The <strong>Claude Sessions</strong> tool window (docked on the right by default) provides three view modes switched under <strong>View Options</strong>:</p>
            <h2>1. Inbox Mode (Zero-Shift Inbox)</h2>
            <p>Action-focused triage grouped by priority:</p>
            <ul>
              <li><strong>Needs You</strong> — sessions waiting for input (<code>NEEDS_INPUT</code>).</li>
              <li><strong>In Motion</strong> — currently running (<code>WORKING</code>) and unread sessions.</li>
              <li><strong>Open in Tabs</strong> — sessions currently open in editor tabs across open IDE windows.</li>
              <li><strong>Pinned</strong> — pinned sessions.</li>
            </ul>
            <p>Hovering freezes list ordering (<em>hover-freeze</em>) so rows do not jump under your cursor. Settling a session provides an inline <strong>Undo</strong> action. Below the buckets sit collapsible <strong>Browse folders</strong> and <strong>Browse workspaces</strong> sections (configure visible IDEA projects and their worktrees via <code>Choose Workspaces...</code>).</p>
            <h2>2. Folders Mode</h2>
            <ul>
              <li>Custom nested folder hierarchy with rename, delete, and <strong>drag &amp; drop</strong>.</li>
              <li>Includes <strong>recent</strong> (newest sessions; default 10, configurable in <code>View Options › Sessions in Recent</code>) and <strong>sessions</strong> (unfiled sessions grouped by project).</li>
              <li>Folders can be <strong>bound to project directories</strong> (automatically collecting sessions including worktrees) and given a default <code>workdir</code>.</li>
              <li>Special folder kinds: <strong>Plan</strong>, <strong>Review</strong>, <strong>Canvas</strong>, and <strong>Bot</strong> (with dedicated icons and counters such as review blocker counts). A plan folder may be a <strong>Claude project</strong>, whose manager runs threads.</li>
            </ul>
            <h2>3. Projects Mode</h2>
            <p>Groups sessions by project, newest project first. Both <code>Folders</code> and <code>Projects</code> modes show a <strong>pinned list</strong> above the tree.</p>
            <h2>View Options</h2>
            <ul>
              <li><strong>This Work Tree</strong> — filters sessions to the current work tree (saved per project).</li>
              <li><strong>Show All Sessions</strong> — includes settled sessions.</li>
              <li><strong>Max Age</strong> — hides sessions older than 3, 7, 14, or 30 days.</li>
              <li><strong>Density</strong> (<code>Compact</code> / <code>Loose</code>), shared font size controls, <strong>Single Click</strong>, and <strong>Follow Active Tab</strong>.</li>
            </ul>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "search",
        category = HelpCategory.TOOL_WINDOWS,
        title = "Full-Text Conversation Search",
        summary = "How session search and the SQLite FTS5 index in ~/.my-air/search.db work.",
        keywords = listOf("search", "ctrl+f", "fts5", "sqlite", "search.db", "trigram", "conversations"),
        bodyHtml = """
            <p>The search bar (<code>Ctrl+F</code>) in <strong>Claude Sessions</strong> filters sessions by metadata (title, directory, branch) and by full conversation content simultaneously.</p>
            <h2>Conversation Index (Search in Conversations)</h2>
            <ul>
              <li>The <strong>Search in Conversations</strong> toggle beside the search field (enabled by default) queries the SQLite FTS5 index stored at <code>~/.my-air/search.db</code>.</li>
              <li>Indexes human prompts and assistant text replies (excluding tool calls, tool results, and thinking blocks).</li>
              <li>Uses a <strong>trigram</strong> tokenizer: case- and diacritic-insensitive (words shorter than 3 characters do not match the content index, though title/path matching still applies).</li>
              <li>All terms in a query must appear in the same message. The same index powers the <code>my_air_sessions_find</code> MCP tool.</li>
            </ul>
            <p>The index updates incrementally after every refresh and is shared across all running IDE instances.</p>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "session-context",
        category = HelpCategory.TOOL_WINDOWS,
        title = "Session Context Tool Window",
        summary = "Detail cards for the active session: context meter, Git diff, background tasks, MCP, and skills.",
        keywords = listOf("session context", "context", "tokens", "cost", "meter", "distill", "diff", "plannotator", "branch diff", "skills", "mcp", "background tasks"),
        bodyHtml = """
            <p>The secondary <strong>Session Context</strong> tool window displays live detail cards for the active session tab (including plan, review, canvas, and bot managers).</p>
            <h2>Cards</h2>
            <ul>
              <li><strong>Model, effort &amp; profile</strong> — quick summary plus <strong>Continue this session</strong> and <strong>Distill &amp; Continue</strong> actions.</li>
              <li><strong>Context &amp; Usage</strong> — context window meter (tokens, percent, warning level), cache hit rate, and estimated cost.</li>
              <li><strong>Git &amp; changes vs base</strong> — project, worktree, branch, and stored base (<code>myAirBase</code>) with base switching. Change tree filters: <code>All</code>, <code>Not pushed</code>, <code>Uncommitted</code>, and <code>Commits</code>. Supports per-file diff, combined diff, tree view, <strong>Plannotator</strong>, and the optional <strong>Branch Diff</strong> plugin.</li>
              <li><strong>Directories &amp; files</strong> — added directories (<code>--add-dir</code>), files written outside the repo, generated <code>md</code>/<code>html</code> outputs, and artifacts.</li>
              <li><strong>Background Tasks</strong> — active and completed background subagents/tasks with status, duration, and usage. Clicking opens <strong>BackgroundTaskView</strong> (subagent JSONL timeline, ANSI shell/workflow logs, monitor event stream with live follow and search).</li>
              <li><strong>MCP &amp; skills</strong> — MCP servers (with call counts) and skills grouped by plugin. Skills can be <strong>pinned</strong> and inserted as <code>/&lt;skill&gt; </code> directly into the terminal prompt (without submitting).</li>
            </ul>
        """.trimIndent(),
    ),

    // --- 4. Launching & Profiles ---
    HelpTopic(
        id = "starting-sessions",
        category = HelpCategory.LAUNCHING,
        title = "Starting New Sessions",
        summary = "All launch flows: plain session, worktree, prompt composer, and branch finder.",
        keywords = listOf("new session", "prompt", "composer", "worktree", "paste", "image", "find branch", "effort", "find", "search", "ctrl+f", "messages", "alt+shift+y"),
        bodyHtml = """
            <p>New sessions can be started from the main toolbar, the <strong>Claude Sessions</strong> toolbar, the <code>Tools</code> menu, or the empty editor state.</p>
            <ul>
              <li><strong>New Claude Session</strong> — launches <code>claude</code> directly in the project directory.</li>
              <li><strong>New Claude Session in Worktree...</strong> — pick a branch and get a new worktree on it, or on a new branch off it, under <code>Worktrees directory</code> (default <code>.claude/worktrees/&lt;name&gt;</code>), copying files matching <code>.worktreeinclude</code>. When a clean worktree no session uses holds the branch already, the session starts there; when the main checkout or a busy one holds it, on a new branch off it. No worktree is removed to free a branch.</li>
              <li><strong>New Claude Session with Prompt...</strong> — Air-style composer popup (also shown when no editor tab is open). Configure the first message, preset, model, effort, profile, workspace (current checkout, new worktree, new branch in worktree, or existing worktree), and optional <strong>Plan</strong> toggle.</li>
              <li><strong>Pasting images &amp; files</strong> — pasted screenshots or copied files are saved under <code>~/.my-air/images/</code> and inserted as <code>@path</code> mentions.</li>
              <li><strong>Find Claude Session Branch and Worktree...</strong> — extracts branch names and worktrees from clipboard text, offering <code>Start Here</code>, <code>New Worktree</code>, and <code>Recreate Worktree</code>.</li>
              <li><strong>New Session Here</strong> — opens a new session in the target session's directory and folder with a quick effort choice (<code>low</code>, <code>medium</code>, <code>high</code>).</li>
              <li><strong>Images Claude looked at</strong> — in the session view, a tool call whose result holds images, such as a screenshot, says how many at the end of its line. Click the count, or <code>[image]</code> in the unfolded result, to open one in the IDE's image viewer.</li>
              <li><strong>Rewind to here / New session from here</strong> — in the session view, beside the time of each of your messages and in its context menu. The first takes the conversation back to before the message and puts it into the message field; the second opens a new session with the conversation up to there, with a model and effort of its own, and leaves this one as it is.</li>
              <li><strong>Find in the conversation</strong> — <code>Ctrl+F</code> in the session view, from the thread or the message field, searches the whole conversation: your messages, Claude's answers, and the commands and outputs in folded or hidden work. <code>Enter</code> or <code>F3</code> goes to the next match, <code>Shift+Enter</code> or <code>Shift+F3</code> to the previous one, and <code>Escape</code> closes the search and folds again what it opened.</li>
              <li><strong>Go to Your Message...</strong> — <code>Alt+Shift+Y</code> in the session view, or the button at the left edge of the thread, lists the messages you wrote in the whole conversation, with the one you are reading marked. Type to narrow the list, choose with the arrows and <code>Enter</code> or with a click, and the thread goes to that message. <code>Escape</code> closes the list.</li>
              <li><strong>Files changed in a turn</strong> — in the session view, a line under Claude's answer counts the files the turn changed and opens to their list. A file shows its content before and after that turn in the IDE's diff, whatever changed later; <code>Open file</code> opens the file as it is now, <code>Open all diffs</code> goes through all of them. Files changed only by commands, subagents or MCP tools may be missing, and the list says so when any ran.</li>
              <li><strong>Remarks on changed lines</strong> — in the diff of a turn, click the mark in the gutter or press <kbd>Ctrl+Shift+X</kbd> on a line or a selection, on either side, and write a remark. <code>Put ... Remarks into Message</code> in the diff's toolbar, or <code>Put into Message</code> above the message field, writes those of all files below your draft, with file, lines and quote; you check and send it. Until then they are kept, also when the diff, the tab or the IDE closes.</li>
            </ul>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "presets-and-variants",
        category = HelpCategory.LAUNCHING,
        title = "Session Configurations (Presets) & Fan-out",
        summary = "Saved launch presets, per-preset MCP disabling, and parallel variant fan-out.",
        keywords = listOf("preset", "configuration", "presets.json", "variant", "fan-out", "disable mcp", "same settings", "save as"),
        bodyHtml = """
            <p>Configurations (presets) are stored in <code>~/.my-air/presets.json</code> and edited in <code>Settings › Tools › My Air › Session Configurations</code>. Each preset can appear as its own toolbar button.</p>
            <h2>What a Preset Stores</h2>
            <ul>
              <li>Name, Claude profile, working directory, optional worktree base, and extra directories (<code>--add-dir</code>).</li>
              <li>One or more <strong>model + effort variants</strong> (e.g. <code>opus/high</code>, <code>sonnet/medium</code>).</li>
              <li>Optional opening prompt and <code>askMore</code> flag (opens the composer prefilled instead of launching immediately).</li>
              <li><strong>Disable MCP servers</strong> — disables selected MCP servers for that preset (auto-discovered from <code>.mcp.json</code>; applied via <code>--settings</code> using <code>disabledMcpjsonServers</code> and <code>permissions.deny</code>).</li>
            </ul>
            <h2>Creating from an Existing Session</h2>
            <p>Any session's context menu offers <strong>New Session with Same Settings</strong> and <strong>Save Settings as Configuration...</strong>.</p>
            <h2>Parallel Variant Fan-out</h2>
            <p>When a preset defines multiple variants, the prompt composer shows a <strong>Variants</strong> chip to launch a subset or all variants in parallel. Each variant gets an isolated worktree created atomically from the same base commit, grouped in a shared subfolder and started immediately in the background.</p>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_SETTINGS,
    ),
    HelpTopic(
        id = "profiles",
        category = HelpCategory.LAUNCHING,
        title = "Claude Profiles",
        summary = "Multiple isolated CLAUDE_CONFIG_DIR accounts and logins inside one IDE.",
        keywords = listOf("profile", "profiles.json", "claude_config_dir", "account", "login", "copy"),
        bodyHtml = """
            <p>Profiles let you run multiple independent Claude Code accounts/configs side by side (e.g. personal and work), each with its own <code>CLAUDE_CONFIG_DIR</code>. Stored in <code>~/.my-air/profiles.json</code> and managed in <code>Settings › Tools › My Air › Claude Profiles</code>.</p>
            <h2>Creating a Profile</h2>
            <ul>
              <li><strong>Add</strong> and <strong>Remove</strong> take effect immediately (no <em>Apply</em> button required).</li>
              <li>The dialog suggests <code>~/.my-air/claude-profiles/&lt;name&gt;</code> and lets you copy selected items once from the default profile (availability is checked off the EDT).</li>
              <li>After creation, My Air opens a session tab for the profile's first login and displays the <code>claude mcp add</code> command to copy.</li>
            </ul>
            <h2>Safety</h2>
            <p>The <code>default</code> profile cannot be removed. Removing any other profile is refused while it is in use by a live session, open tab, detached process, or plan/review manager. Removing a profile entry never deletes files from disk.</p>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_SETTINGS,
    ),

    // --- 5. Git & Worktrees ---
    HelpTopic(
        id = "worktrees-manager",
        category = HelpCategory.GIT_WORKTREES,
        title = "Worktrees Manager",
        summary = "Dedicated tab for inspecting worktrees, Haiku diff analysis, and safe cleanup.",
        keywords = listOf("worktree", "manager", "cleanup", "remove", "stash", "trash", "haiku", "verdict", "safe", "review", "active"),
        bodyHtml = """
            <p><strong>Worktrees Manager</strong> (<code>myair-worktrees://manager</code>, accessible from the <code>Tools</code> menu and the Sessions Dashboard) replaces the old modal cleanup dialog with a dedicated Master–Detail triage tab.</p>
            <h2>Safety Verdicts</h2>
            <ul>
              <li><strong>SAFE</strong> — nothing in it is kept nowhere else, and no session needs it.</li>
              <li><strong>REVIEW</strong> — holds something of its own: uncommitted changes, commits on no branch, files git ignores that the main checkout lacks or has with other content (build output does not count), submodules, unmerged commits, or unsettled sessions.</li>
              <li><strong>ACTIVE</strong> — used by a Claude session or an IDE window, locked, or holding another worktree inside.</li>
            </ul>
            <h2>Inspector &amp; Haiku Diff Assessment</h2>
            <p>The detail pane displays uncommitted files, attached Claude sessions, disk size, and stash count for the branch. For dirty worktrees, you can run a Haiku diff assessment returning <code>DISPOSABLE</code>, <code>UNCERTAIN</code>, or <code>IMPORTANT</code>.</p>
            <h2>Removal Modes</h2>
            <ul>
              <li><strong>Remove Worktree</strong> — for a worktree without uncommitted changes.</li>
              <li><strong>Stash &amp; Remove</strong> — puts modified, staged, and untracked files into <code>git stash</code> first.</li>
              <li><strong>Discard Changes &amp; Remove...</strong> — deletes the uncommitted changes with it.</li>
            </ul>
            <p>Whatever would be lost for good is named and asked about first, and read again right before the removal: anything new since the question keeps the worktree. <strong>Clean All Safe</strong> never removes a worktree that holds something of its own. Removed directories are moved to a sibling <code>.myair-trash/</code> folder and deleted in the background; merged local branches are deleted too when asked.</p>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_WORKTREES,
    ),
    HelpTopic(
        id = "branches-and-diffs",
        category = HelpCategory.GIT_WORKTREES,
        title = "Branch Bases, Naming & .worktreeinclude",
        summary = "Tracking myAirBase, Haiku branch name suggestions, and worktree setup automation.",
        keywords = listOf("branch", "myairbase", "base", "jira", "haiku", "worktreeinclude", "mcp.json", "diff"),
        bodyHtml = """
            <ul>
              <li><strong>Stored base branch</strong> — whenever a branch is created in a worktree or its base is changed from <code>Session Context</code> / <code>Review</code>, My Air stores it in Git config as <code>branch.&lt;branch&gt;.myAirBase</code>.</li>
              <li><strong>Haiku branch name suggestions</strong> — clicking <em>Suggest</em> in the new branch popup runs <code>claude -p --model haiku</code>. If <strong>Jira tools for branch names</strong> are configured, Haiku can read the referenced Jira issue while preserving its ticket key.</li>
              <li><strong><code>.worktreeinclude</code> copying</strong> — gitignored untracked files listed in the main checkout's <code>.worktreeinclude</code> are automatically copied into each new worktree.</li>
              <li><strong>Safe <code>.mcp.json</code> defaults</strong> — undecided project MCP servers found in <code>.mcp.json</code> are written to <code>disabledMcpjsonServers</code> inside the new worktree's <code>.claude/settings.local.json</code>.</li>
            </ul>
        """.trimIndent(),
    ),

    // --- 6. Dashboard, Plans, Review, Canvas ---
    HelpTopic(
        id = "dashboard",
        category = HelpCategory.WORKSPACES,
        title = "Sessions Dashboard (Dispatch Deck)",
        summary = "Workspace-wide overview with Flight Strip, 3 lenses, and Haiku session analysis.",
        keywords = listOf("dashboard", "dispatch deck", "flight strip", "pulse", "open work", "cleanup", "analyze", "haiku", "verdict"),
        bodyHtml = """
            <p><strong>Sessions Dashboard</strong> (<code>myair-dashboard://sessions</code>, <code>Tools › Open Sessions Dashboard</code>) gives a workspace-wide view across all sessions, plans, reviews, and scheduled tasks.</p>
            <h2>Flight Strip &amp; Three Lenses</h2>
            <ul>
              <li><strong>Pulse</strong> — cross-surface attention feed: sessions needing input or unread, plan blockers, open review decisions, and scheduled task alerts.</li>
              <li><strong>Open Work</strong> — active and unfinished sessions with signal filters, urgency sorting, and Haiku analysis actions.</li>
              <li><strong>Cleanup</strong> — sessions ready to settle plus a quick button to open <strong>Worktrees Manager</strong>.</li>
            </ul>
            <h2>Live Triage Inspector</h2>
            <p>Passive right-hand inspector (never wakes <code>claude</code>): shows the last prompt/reply from the transcript, brief tasks, context usage, Haiku verdict, and Git changes. Press <strong>A</strong> or click <strong>Analyze visible</strong> to run background analyses saved to <code>~/.my-air/analysis/</code>.</p>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_DASHBOARD,
    ),
    HelpTopic(
        id = "plans",
        category = HelpCategory.WORKSPACES,
        title = "Plan Folders (Plan View)",
        summary = "Milestones, tasks, requirements, questions, decisions, and a dedicated plan manager session.",
        keywords = listOf("plan", "milestone", "task", "requirement", "question", "decision", "constraint", "manager", "turn into plan", "codeshape"),
        bodyHtml = """
            <p>Any folder in <strong>Folders</strong> mode can become a plan folder. <strong>Open Plan</strong> opens a dedicated <code>myair-plan://&lt;folderId&gt;</code> tab with the interactive plan on the left and its <strong>manager session</strong> on the right.</p>
            <p>The tab lists, from the top: what <strong>needs you</strong>, open questions, the tasks, and then the other sections. The icon of the plan, on its tab, in the tree and in its header, turns while its manager or a task's session works.</p>
            <h2>Plan Sections</h2>
            <ul>
              <li><strong>Ideal state</strong> — Markdown goal description.</li>
              <li><strong>Constraints</strong> — project rules and boundaries.</li>
              <li><strong>Questions</strong> (<code>Q&lt;n&gt;</code>) — open questions answerable directly inline.</li>
              <li><strong>Decisions</strong> (<code>D&lt;n&gt;</code>) — active and revoked design decisions, with clickable links to the originating session.</li>
              <li><strong>Requirements</strong> (<code>R&lt;n&gt;</code>) — requirements with evidence-derived status; a click on one shows its evaluation mode, tasks and evidence (including clickable <code>trace &lt;session&gt;#&lt;event&gt;</code> links back to session transcripts).</li>
              <li><strong>Milestones &amp; Tasks</strong> (<code>M&lt;n&gt;</code>, <code>T&lt;n&gt;</code>) — status, next step, and linked sessions (sessions attach via <code>plan_task</code> in <code>my_air_set_brief</code>).</li>
              <li><strong>Code review</strong> — blockers mirrored from a linked review folder.</li>
            </ul>
            <p>Supports inline editing, task filters, hide-done toggle, and <strong>Codeshape</strong> rendering. Promote any existing session to manage a new plan with <strong>Turn into Plan...</strong>. Every structural edit can be reverted via snapshot history (<code>my_air_history_list</code> / <code>my_air_history_restore</code>).</p>
            <p>To have the manager hand tasks to background sessions working at the same time, choose <strong>Coordinate Threads...</strong>; see the topic <strong>Claude Projects</strong>.</p>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "claude-projects",
        category = HelpCategory.WORKSPACES,
        title = "Claude Projects (Coordinator & Threads)",
        summary = "A plan whose manager hands its tasks to background sessions working at the same time and hears back from them.",
        keywords = listOf("project", "projects", "claude projects", "coordinator", "thread", "parallel", "background", "memory", "note", "pause", "report", "worktree", "suggested"),
        bodyHtml = """
            <p>A <strong>Claude project</strong> is a plan folder whose manager is a <strong>coordinator</strong>: it hands the plan's tasks to <strong>threads</strong>, Claude Code sessions that work at the same time in the background, each in its own worktree and branch. When a thread finishes a turn, its last message wakes the coordinator. Everything runs on this machine, and threads go on while the IDE is closed.</p>
            <p>Use one for work that splits into tasks which do not wait for each other. For a single line of work a plan with its manager is enough.</p>
            <h2>Getting One</h2>
            <ul>
              <li><strong>New Claude Project...</strong> in the folder tree's menu asks for a name, the goal, a directory and who starts threads: the coordinator as it sees fit, or you from its proposals.</li>
              <li><strong>Turn into Claude Project...</strong> on a session's menu makes the session the coordinator of a new plan and asks it to fill the plan from its conversation. The session is started again; its conversation goes on.</li>
              <li><strong>Coordinate Threads...</strong> on a plan (its menu in the tree, or the <strong>⋮</strong> menu of the plan tab's header) turns an existing plan into one. Its manager is started again and its conversation goes on.</li>
            </ul>
            <p>Or ask a session for one: it makes the project with <code>my_air_project_create</code> and may become its coordinator. A session that runs already hears of finished threads only after <strong>Restart Coordinator</strong> on the Threads card.</p>
            <h2>From Goal to Result</h2>
            <ol>
              <li>Tell the coordinator, in its session beside the plan, what you want done. It writes the tasks into the plan and starts threads on them, or leaves them under <strong>Suggested</strong> when the project is set to propose.</li>
              <li>Go on with something else; the tab may be closed. Each report wakes the coordinator, which updates the task and tells you the outcome in a few lines. Its session is then unread; the threads' sessions are not.</li>
              <li>When a thread needs a permission, only you can answer: click it under <strong>Needs you</strong>.</li>
              <li>Look at the result under <strong>Ready for review</strong>. Tell the coordinator what to correct; the same thread goes on with it.</li>
              <li>The coordinator closes a task when nothing of it is left to review or merge. Otherwise tell it you accept the result, or choose <strong>Resolve</strong>. Merge the branch yourself, then <strong>Remove Worktree...</strong>.</li>
            </ol>
            <p>Under the progress the tab shows how many tokens the project's sessions used together, cache reads included; the tooltip splits the number.</p>
            <h2>The Threads Card</h2>
            <ul>
              <li><strong>Needs you</strong> — a thread waits for a permission, or its start or turn failed. Click it to open the session. What the coordinator needs you to decide is in the yellow box above.</li>
              <li><strong>Ready for review</strong> — its branch has changes: <strong>Show Changes vs Base</strong> or <strong>Start Review</strong> from its menu.</li>
              <li><strong>Working</strong>, <strong>Idle</strong> and <strong>Resolved</strong> (its task is done or canceled).</li>
              <li><strong>Suggested</strong> — tasks that could get a thread now; <strong>Start</strong> gives them one. Any task's menu has <strong>Start Thread</strong> too.</li>
            </ul>
            <p>A thread's menu also has <strong>Stop</strong>, <strong>Continue in Background...</strong>, <strong>Resolve</strong> and <strong>Remove Worktree...</strong>, which says what would be lost. <strong>Pause Project</strong> stops the working threads and starts and delivers nothing until you resume. <strong>Project Settings...</strong> holds the number of threads working at once and the base branch, model, effort, permission mode, added directories and disabled MCP servers of new threads.</p>
            <h2>Memory</h2>
            <p>The coordinator and the threads keep notes for later threads; the <strong>Memory</strong> card opens and deletes them. Each is a Markdown file in <code>~/.my-air/projects/&lt;folderId&gt;/memory/</code> and may be edited there.</p>
            <h2>Good to Know</h2>
            <ul>
              <li>Each thread is a whole session and uses your limits as one. The number working at once is 3 unless you change it.</li>
              <li>My Air never merges, pushes or opens pull requests for a project.</li>
              <li>The coordinator works through the <code>my_air_*</code> tools, so the bundled <strong>MCP Server</strong> has to be on.</li>
              <li>Claude starts threads only in a directory it trusts: when a start fails with <code>Workspace not trusted</code>, open a session there once and confirm its question.</li>
              <li><strong>Reports do not reach it</strong> on the Threads card means that the session became the manager while it ran; <strong>Restart Coordinator</strong> beside it helps, and the conversation goes on.</li>
              <li>Deleting the project's folder stops its threads after a question; branches and worktrees stay.</li>
            </ul>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "reviews",
        category = HelpCategory.WORKSPACES,
        title = "Review Folders",
        summary = "File Lenses, viewed coverage, PSI semantic noise folding, background reviewers, and plan mirroring.",
        keywords = listOf("review", "code review", "reviewer", "finding", "blocker", "claude --bg", "fix with claude", "mirror", "file lenses", "chapters", "viewed", "uncategorized", "hide noise", "psi", "semantic diff"),
        bodyHtml = """
            <p>A review folder (<code>myair-review://&lt;folderId&gt;</code>, created via <strong>New Review...</strong> in the tree context menu) tracks code review of a branch against its <code>base</code>.</p>
            <h2>File Lenses &amp; Coverage</h2>
            <ul>
              <li><strong>Chapters as File Lenses</strong> — group changed files into logical reading chapters with optional 1-based line <code>ranges</code> (<code>L10-42</code>) when a long file spans multiple chapters. Any changed file outside all chapters is surfaced under <strong>Uncategorized</strong>.</li>
              <li><strong>Viewed checkboxes</strong> — tick files as you review them (or update via <code>set_viewed</code>); the <strong>Explanation</strong> header shows live progress (<code>viewed X/Y (Z%) · N uncategorized</code>).</li>
              <li><strong>Chapter &amp; Signal Diff</strong> — click <strong>Open Chapter Diff</strong> on any chapter to inspect only its files in a Combined Diff tab, or <strong>Open Signal Diff</strong> to open all non-noise changes at once.</li>
            </ul>
            <h2>Semantic Noise Folding (Native PSI)</h2>
            <ul>
              <li>My Air classifies changed files off the EDT using IntelliJ's native project roots and PSI (<code>TestSourcesFilter</code>, <code>GeneratedSourcesFilter</code>, <code>PsiManager</code>) plus structural heuristics: <code>test</code>, <code>generated</code>, <code>docs</code>, <code>lockfile</code>, <code>imports</code>, <code>formatting</code>, and <code>deleted</code>.</li>
              <li>Toggle <strong>Hide noise</strong> in the <strong>Explanation</strong> header to fold noise files per chapter with a one-click <strong>Show</strong> override.</li>
            </ul>
            <h2>Background Reviewers &amp; Findings</h2>
            <ul>
              <li>Launching a reviewer starts a background job (<code>claude --bg</code>) in the configured review profile. Run status (<code>running</code>, <code>waiting</code>, <code>stopped</code>, <code>reported</code>, <code>failed</code>) updates live from the registry.</li>
              <li>Reviewers submit structured results via <code>my_air_review_report</code>; My Air merges findings, marks potentially fixed items as files change, and offers <strong>Fix with Claude</strong>.</li>
              <li>Standing blockers automatically mirror into a linked plan folder when configured.</li>
            </ul>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "canvases",
        category = HelpCategory.WORKSPACES,
        title = "Canvas Folders (OpenUI & Diagrams)",
        summary = "Embedded JCEF OpenUI board with CodePeek, ELK C4 layouts, code-linked diagrams, and semantic diff folding.",
        keywords = listOf("canvas", "openui", "jcef", "webview", "board", "read-only", "stack", "add canvas", "codepeek", "stale", "selection toolbar", "contents rail", "elk", "c4", "sequence", "callstackdiff", "databaselens", "flowtour", "diff", "hide noise"),
        bodyHtml = """
            <p>A canvas folder (<code>myair-canvas://&lt;folderId&gt;</code>, created via <strong>New Canvas...</strong> or <strong>Add Canvas...</strong> on a session) pairs an interactive JCEF webview board with a manager session.</p>
            <h2>Frames &amp; Code-Linked UX</h2>
            <ul>
              <li>Agents create and update frames (keeping the newest 50) using OpenUI via <code>my_air_canvas_show</code> and <code>my_air_canvas_patch</code> (with revision checks via <code>openUiRev</code>).</li>
              <li><strong>CodePeek &amp; Anchor Drift</strong> — live read-only code snippets pulled off the EDT from the worktree (supporting line ranges, <code>base</code>/<code>head</code>/<code>diff</code> sides, PSI <code>symbol</code> navigation, and <code>anchorQuotes</code> with automatic <code>stale</code> detection when source files change).</li>
              <li><strong>Selection Toolbar &amp; Contents Rail</strong> — selecting any text or code snippet pops up <strong>Ask Manager</strong> and <strong>Copy Ref</strong>; long frames display a right-edge <strong>Contents Rail</strong> for quick section jumping.</li>
              <li><strong>Semantic Diff Folding</strong> — the <code>Diff</code> component classifies noise files (<code>test</code>, <code>docs</code>, <code>generated</code>, <code>lockfile</code>) and import/formatting-only hunks with a <strong>Hide noise</strong> toolbar toggle (or <code>hideNoise: true</code>).</li>
            </ul>
            <h2>Diagrams &amp; ELK Auto-Layout</h2>
            <ul>
              <li><strong>Board</strong> supports <code>layout: "elk"</code> automatic graph layout, C4 shape kinds (<code>person</code>, <code>system</code>, <code>container</code>, <code>database</code>, <code>queue</code>, <code>external</code>), and clickable code <code>ref</code> badges (<code>↗</code>).</li>
              <li><strong>On-demand diagram components</strong> (loaded via <code>my_air_canvas_language(components)</code>):
                <ul>
                  <li><code>SequenceDiagram</code> — interactive message sequence with clickable steps and live <code>CodePeek</code> panel.</li>
                  <li><code>CallStackDiff</code> — added/removed/modified call hierarchy with call-site jump links.</li>
                  <li><code>DatabaseLens</code> — schema cards and use-case read/write/delete highlights.</li>
                  <li><code>FlowTour</code> — stepped ELK flowchart walkthrough with keyboard navigation (<code>←</code>/<code>→</code>), Play/Pause, and synchronized code view.</li>
                </ul>
              </li>
            </ul>
            <h2>View Actions</h2>
            <ul>
              <li><strong>Show Canvas Panel</strong> — show or hide the board beside the terminal.</li>
              <li><strong>Read-Only Board</strong> — lock editing and dragging while keeping clicks active.</li>
              <li><strong>Canvas Above Session</strong> — stack the board above the session instead of side by side.</li>
            </ul>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "trace-archaeology",
        category = HelpCategory.WORKSPACES,
        title = "Trace Archaeology (Local-Only)",
        summary = "Trace code lines and commits back to the Claude Code session that wrote them — strictly local.",
        keywords = listOf("trace", "archaeology", "blame", "notes", "refs/notes/my-air-sessions", "tracequote", "opensession", "transcript", "bitbucket", "local"),
        bodyHtml = """
            <p><strong>Trace Archaeology</strong> answers <em>"why was this code written this way?"</em> by linking Git commits and line ranges back to the exact Claude Code session turns that produced them.</p>
            <h2>100% Local — Zero Remote Pollution</h2>
            <ul>
              <li>Manual links are stored strictly in local Git notes (<code>refs/notes/my-air-sessions</code>) via <code>my_air_trace_link</code> — My Air never adds commit trailers and never pushes notes to <code>origin</code> or Bitbucket.</li>
              <li><code>my_air_trace_blame</code> resolves a file or line range in priority order: local Git notes &rarr; commits recorded in local session transcripts &rarr; sessions that edited the file.</li>
              <li><code>my_air_trace_read</code> reads compact user/assistant turns (with optional keyword query, turn slice, or tool calls) from any local session transcript.</li>
            </ul>
            <h2>Canvas &amp; Plan Integration</h2>
            <ul>
              <li><strong><code>TraceQuote</code> on Canvas</strong> — renders a cited transcript excerpt; clicking opens an inline Transcript Peek Drawer with surrounding turns and an <strong>Open Session</strong> button (<code>@OpenSession</code>).</li>
              <li><strong>Plan Trace Evidence</strong> — requirements accept <code>trace &lt;session&gt;#&lt;event&gt; ["&lt;quote&gt;"]</code> evidence that opens the referenced session directly from the Plan tab.</li>
            </ul>
        """.trimIndent(),
    ),

    // --- 7. Bots & Schedule ---
    HelpTopic(
        id = "scheduled-tasks",
        category = HelpCategory.AUTOMATION,
        title = "Scheduled Tasks",
        summary = "Recurring Claude sessions started at fixed weekday times while an IDE is open.",
        keywords = listOf("scheduled", "schedule", "cron", "tasks", "run now", "catch-up", "automation"),
        bodyHtml = """
            <p>The <strong>Scheduled Tasks</strong> tab (<code>myair-scheduled://tasks</code>, <code>Tools › Scheduled Tasks</code>) manages recurring runs stored in <code>~/.my-air/scheduled-tasks.json</code>.</p>
            <ul>
              <li>Evaluated every <strong>30 seconds</strong> while any IDE running My Air is open.</li>
              <li>If the machine slept past a scheduled time, <em>catch-up</em> runs the missed slot within the configured window.</li>
              <li>Runs launch as detached interactive sessions. Slots are claimed atomically so multiple open IDE windows never duplicate a run.</li>
              <li>If a previous run is still active, the next slot is skipped with a clear reason recorded in history.</li>
              <li>Click <strong>Run Now</strong> to trigger any task immediately.</li>
            </ul>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_SCHEDULED,
    ),
    HelpTopic(
        id = "bots",
        category = HelpCategory.AUTOMATION,
        title = "Autonomous Bots",
        summary = "Bot folders with SOUL.md, MEMORY.md, triggers, cheap gatekeeper, and worker spawning.",
        keywords = listOf("bot", "bots", "soul.md", "memory.md", "trigger", "gatekeeper", "template", "repo-gardener", "spawn_worker"),
        bodyHtml = """
            <p>A <strong>Bot</strong> (<code>myair-bot://&lt;folderId&gt;</code>, created via <code>Tools › New Bot...</code> or the tree menu) is an autonomous folder with its own identity, persistent memory, and triggers.</p>
            <h2>Built-in Templates</h2>
            <p>Choose from <code>repo-gardener</code>, <code>daily-digest</code>, <code>dep-audit</code>, <code>test-watcher</code>, or <code>custom</code> (with optional <code>SOUL.md</code> import).</p>
            <h2>Bot Panel Tabs</h2>
            <ul>
              <li><strong>Overview &amp; Runs</strong> — Active/Paused toggle, <strong>Run Now</strong>, and trigger run history.</li>
              <li><strong>Soul &amp; Memory</strong> — built-in editors for <code>SOUL.md</code> (injected via <code>--append-system-prompt-file</code>) and <code>MEMORY.md</code> (snapshotted under <code>memory-history/</code>).</li>
              <li><strong>Triggers &amp; Settings</strong> — weekly, interval, or manual triggers.</li>
            </ul>
            <h2>Gatekeeper &amp; Isolated Workers</h2>
            <p>Before starting a full session, a bot can run a cheap gatekeeper (shell probe and/or Haiku evaluation) to skip unnecessary runs (<code>GATE_SKIPPED</code>). Bots can run in isolated git worktrees and delegate tasks via <code>my_air_bot_spawn_worker</code>.</p>
        """.trimIndent(),
    ),

    // --- 8. Integrations & Remote ---
    HelpTopic(
        id = "mcp-tools",
        category = HelpCategory.INTEGRATIONS,
        title = "MCP Tools (my_air_*)",
        summary = "Full reference of tools exposed through the IDE's bundled MCP server.",
        keywords = listOf("mcp", "tools", "my_air_", "api", "agent", "folders", "brief", "plan", "review", "canvas", "bot", "trace", "blame"),
        bodyHtml = """
            <p>When the bundled <strong>MCP Server</strong> plugin is enabled (<code>Settings › Tools › MCP Server</code>), My Air exposes seven toolsets (<code>FoldersMcpToolset</code>, <code>ProjectsMcpToolset</code>, <code>BriefMcpToolset</code>, <code>ReviewMcpToolset</code>, <code>CanvasMcpToolset</code>, <code>BotMcpToolset</code>, <code>TraceMcpToolset</code>):</p>
            <h2>Sessions, Folders &amp; Plans</h2>
            <table>
              <tr><th>Tool</th><th>Purpose</th></tr>
              <tr><td><code>my_air_sessions_find</code></td><td>Search sessions by date, folder, filed state, and conversation text (FTS5).</td></tr>
              <tr><td><code>my_air_session_tail</code></td><td>Read the most recent messages of a session.</td></tr>
              <tr><td><code>my_air_session_start</code></td><td>Start a new session tab (preset, model, effort, profile, worktree, base, plan task, folder).</td></tr>
              <tr><td><code>my_air_session_resume</code></td><td>Go on with a finished session in its tab, with a new message.</td></tr>
              <tr><td><code>my_air_folders_get</code> / <code>apply</code></td><td>Read and atomically edit the folder tree and file sessions.</td></tr>
              <tr><td><code>my_air_plan_get</code> / <code>apply</code></td><td>Read and atomically update milestones, tasks, requirements, questions, decisions, and constraints.</td></tr>
              <tr><td><code>my_air_plan_set_manager</code></td><td>Assign a session as a plan's manager.</td></tr>
              <tr><td><code>my_air_project_create</code></td><td>Make a Claude project, in a new folder or from an existing plan.</td></tr>
              <tr><td><code>my_air_project_get</code> / <code>apply</code></td><td>Read a Claude project's settings, threads and memory; change settings, keep or drop notes, pause, resume, stop a thread.</td></tr>
              <tr><td><code>my_air_thread_start</code></td><td>Start a thread on a plan task, or wake the one it has.</td></tr>
              <tr><td><code>my_air_history_list</code> / <code>restore</code></td><td>List and restore snapshots of previous structure or plan changes.</td></tr>
              <tr><td><code>my_air_set_brief</code></td><td>Record a session's goal/tasks, link a plan task, and optionally set its folder and title.</td></tr>
            </table>
            <h2>Review, Canvas, Trace &amp; Bots</h2>
            <table>
              <tr><th>Tool</th><th>Purpose</th></tr>
              <tr><td><code>my_air_review_get</code> / <code>apply</code> / <code>report</code></td><td>Read review state (with Git facts, <code>uncategorized</code>, and <code>coverage</code>), edit File Lenses/<code>viewed</code>/base, and submit reviewer findings.</td></tr>
              <tr><td><code>my_air_canvas_show</code> / <code>patch</code> / <code>get</code> / <code>apply</code> / <code>language</code></td><td>Create and patch OpenUI frames, read canvas state, manage frames, and load on-demand diagram component specs.</td></tr>
              <tr><td><code>my_air_canvas_set_manager</code></td><td>Assign a session as a canvas's manager.</td></tr>
              <tr><td><code>my_air_trace_blame</code> / <code>read</code> / <code>link</code></td><td>Trace files/lines to originating Claude sessions, read compact transcript turns, and attach local-only Git notes (<code>refs/notes/my-air-sessions</code>).</td></tr>
              <tr><td><code>my_air_bot_get</code> / <code>soul_update</code> / <code>memory_update</code></td><td>Read bot state and update <code>SOUL.md</code> / <code>MEMORY.md</code>.</td></tr>
              <tr><td><code>my_air_bot_triggers_apply</code> / <code>run_now</code> / <code>spawn_worker</code></td><td>Edit triggers, trigger an immediate run, and spawn an isolated worker in a worktree.</td></tr>
            </table>
        """.trimIndent(),
    ),
    HelpTopic(
        id = "taskbar-and-http",
        category = HelpCategory.INTEGRATIONS,
        title = "Windows Taskbar Widget & Local HTTP API",
        summary = "Windows 11 WPF taskbar app and loopback HTTP API for browser extensions.",
        keywords = listOf("taskbar", "windows", "widget", "wpf", "http", "api", "token", "chrome", "extension"),
        bodyHtml = """
            <h2>Windows Taskbar Widget (<code>taskbar/</code>)</h2>
            <p>A lightweight .NET 10 WPF app for Windows 11 showing counts of sessions needing input, unread, and working. Hovering displays a flyout list, new arrivals trigger a bubble, and clicking focuses the session in the IDE. Reads <code>~/.my-air/taskbar/board.json</code> and writes focus requests back. Build and run with <code>pwsh taskbar/build.ps1</code>.</p>
            <h2>Local HTTP API (<code>/api/my-air/</code>)</h2>
            <p>Disabled by default. When enabled under <code>Settings › Tools › My Air › Local HTTP API</code>, it runs on the IDE's loopback server (<code>127.0.0.1:&lt;port&gt;/api/my-air/</code>) and requires the <code>X-My-Air-Token</code> header.</p>
            <ul>
              <li><code>GET /api/my-air/health</code> — returns open projects (with <code>origin</code> remote URL), server port, and saved preset names.</li>
              <li><code>POST /api/my-air/sessions/start</code> — matches an open project, optionally runs <code>git fetch</code>, creates a worktree, stores the base branch, and launches a session tab.</li>
            </ul>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_SETTINGS,
    ),
    HelpTopic(
        id = "remote-pwa",
        category = HelpCategory.INTEGRATIONS,
        title = "Android Remote Control (PWA)",
        summary = "Remote HTTP/SSE server and mobile PWA over local Wi-Fi or Tailscale Serve.",
        keywords = listOf("remote", "pwa", "android", "phone", "tailscale", "sse", "pairing", "token", "wifi"),
        bodyHtml = """
            <p>My Air includes an embedded HTTP + SSE server and a mobile <strong>PWA</strong> for controlling sessions from an Android phone or tablet (Chrome › <em>Add to Home screen</em>). Disabled by default.</p>
            <h2>Setup</h2>
            <ul>
              <li>Enable under <code>Settings › Tools › My Air › Android Remote Control</code>.</li>
              <li><strong>Local Wi-Fi (LAN)</strong> — keep <code>0.0.0.0</code> enabled (default port <code>7890</code>).</li>
              <li><strong>Tailscale Serve</strong> — uncheck LAN binding (binds to <code>127.0.0.1</code>), then use <strong>Detect Tailscale</strong> and <strong>Copy tailscale serve</strong> to expose HTTPS securely.</li>
              <li>Open the generated <strong>Pairing URL</strong> on your device. Authentication uses an <code>HttpOnly</code> session cookie; <strong>Revoke Devices</strong> invalidates all paired devices immediately.</li>
            </ul>
            <h2>Capabilities</h2>
            <p>Live session list and counts (SSE), transcript feed and terminal screen snapshot, sending replies and keys, uploading images, starting new sessions, inspecting Git status/diff, and answering plan questions.</p>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_SETTINGS,
    ),

    // --- 9. Settings & Shortcuts ---
    HelpTopic(
        id = "settings",
        category = HelpCategory.REFERENCE,
        title = "All Settings",
        summary = "Complete list of options under Settings › Tools › My Air.",
        keywords = listOf("settings", "options", "myair.xml", "jira", "worktreesdir"),
        bodyHtml = """
            <p>Location: <code>Settings › Tools › My Air</code> (persisted in <code>myAir.xml</code>, shared across all projects in this IDE).</p>
            <table>
              <tr><th>Setting</th><th>Description</th></tr>
              <tr><td><strong>Worktrees directory</strong></td><td>Directory where new worktrees are created (default <code>.claude/worktrees</code>, relative to main checkout).</td></tr>
              <tr><td><strong>Session briefs</strong></td><td>Offers <code>my_air_set_brief</code> to agents and displays briefs (MCP tool list updates after restart).</td></tr>
              <tr><td><strong>Agents file and title their sessions</strong></td><td>Lets <code>my_air_set_brief</code> set a session's folder and title (requires briefs enabled).</td></tr>
              <tr><td><strong>Open sessions in</strong></td><td>Session View (default) or Terminal, for new and resumed sessions and for the managers in plan, review, canvas and bot tabs until you switch one in its header.</td></tr>
              <tr><td><strong>Session tab width</strong></td><td>Terminal column width centered inside wider tabs (<code>0</code> fills the tab).</td></tr>
              <tr><td><strong>Keep sessions running after their tab closes</strong></td><td>Keeps <code>claude</code> running detached after tab close (retires after 60 s idle).</td></tr>
              <tr><td><strong>Jira tools for branch names</strong></td><td>Space-separated MCP tools Haiku may call to read Jira issues when naming branches.</td></tr>
              <tr><td><strong>Local HTTP API</strong></td><td>Enables <code>/api/my-air/</code> on the loopback server protected by <code>X-My-Air-Token</code>.</td></tr>
              <tr><td><strong>Android Remote Control</strong></td><td>Enables the PWA server, LAN/Tailscale binding, port, public HTTPS URL, token, and device revocation.</td></tr>
              <tr><td><strong>Claude Profiles</strong></td><td>Manages <code>CLAUDE_CONFIG_DIR</code> profiles (applies immediately).</td></tr>
              <tr><td><strong>Session Configurations</strong></td><td>Manages presets in <code>~/.my-air/presets.json</code>.</td></tr>
            </table>
        """.trimIndent(),
        actionLink = HelpQuickAction.OPEN_SETTINGS,
    ),
    HelpTopic(
        id = "shortcuts-and-actions",
        category = HelpCategory.REFERENCE,
        title = "Keyboard Shortcuts & Actions",
        summary = "Default shortcuts and full list of Tools menu actions.",
        keywords = listOf("shortcuts", "keyboard", "tools", "menu", "actions", "alt+k", "alt+shift+k", "alt+shift+r", "alt+shift+y"),
        bodyHtml = """
            <h2>Default Keyboard Shortcuts</h2>
            <table>
              <tr><th>Shortcut</th><th>Action</th></tr>
              <tr><td><code>Alt+K</code></td><td><strong>Add to Claude Session</strong> — in a code editor (also in its context menu): put <code>@file#L10-L25</code> for the selected lines, or <code>@file</code>, into the message field of the session you looked at last in the file's work tree. Nothing is sent. When no session is the obvious one, a list asks. Change the shortcut in <code>Settings › Keymap</code>.</td></tr>
              <tr><td><code>Alt+Shift+K</code></td><td><strong>Next Claude Session Needing Me</strong> — cycle to the next session waiting for input or unread.</td></tr>
              <tr><td><code>Alt+Shift+R</code></td><td><strong>Show Replies Panel</strong> — toggle the assistant replies panel beside the terminal.</td></tr>
              <tr><td><code>Alt+Shift+Y</code></td><td><strong>Go to Your Message...</strong> — list your messages in a session view and go to one of them.</td></tr>
              <tr><td><code>Ctrl+F</code></td><td>Search inside <strong>Claude Sessions</strong>.</td></tr>
              <tr><td><code>A</code></td><td>Run Haiku analysis on the selected session in <strong>Sessions Dashboard</strong>.</td></tr>
            </table>
            <h2>Actions in <code>Tools</code> Menu</h2>
            <ul>
              <li><code>New Claude Session</code> — start a new session in the project directory.</li>
              <li><code>New Claude Session in Worktree...</code> — start a session in a fresh worktree.</li>
              <li><code>New Claude Session with Prompt...</code> — open the prompt composer popup.</li>
              <li><code>Find Claude Session Branch and Worktree...</code> — detect branches/worktrees from clipboard text.</li>
              <li><code>Worktrees Manager</code> — inspect and safely clean up linked git worktrees.</li>
              <li><code>Open Sessions Dashboard</code> — open the workspace-wide dispatch deck.</li>
              <li><code>Scheduled Tasks</code> — manage recurring scheduled runs.</li>
              <li><code>New Bot...</code> — create an autonomous bot folder.</li>
              <li><code>Focus Claude Session...</code> — switch to a session open in any IDE window.</li>
              <li><code>Next Claude Session Needing Me</code> — jump to the next session needing attention.</li>
              <li><code>Show Replies Panel</code> / <code>Terminal Font...</code> / <code>Go to Your Message...</code> — session tab view controls.</li>
              <li><code>Show Canvas Panel</code> / <code>Read-Only Board</code> / <code>Canvas Above Session</code> — canvas tab controls.</li>
              <li><code>Install My Air Build and Restart</code> — install <code>build/distributions/my-air-*.zip</code> and restart the IDE.</li>
              <li><code>My Air Help</code> — open this help guide.</li>
            </ul>
        """.trimIndent(),
    ),
)

/** Filters topics by a case-insensitive substring match against title, summary, keywords, category, and body text. */
fun filterHelpTopics(query: String, topics: List<HelpTopic> = HELP_TOPICS): List<HelpTopic> {
    val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (terms.isEmpty()) return topics
    return topics.filter { topic ->
        val haystack = buildString {
            append(topic.title).append(' ')
            append(topic.summary).append(' ')
            append(topic.category.label).append(' ')
            topic.keywords.forEach { append(it).append(' ') }
            append(topic.bodyHtml.replace(HTML_TAG_REGEX, " "))
        }.lowercase()
        terms.all { it in haystack }
    }
}

private val HTML_TAG_REGEX = Regex("<[^>]+>")

/** Groups [topics] preserving the declared order of [HelpCategory]. */
fun groupHelpTopics(topics: List<HelpTopic>): List<Pair<HelpCategory, List<HelpTopic>>> =
    HelpCategory.entries.mapNotNull { category ->
        val items = topics.filter { it.category == category }
        if (items.isEmpty()) null else category to items
    }

/** Renders a single [HelpTopic] as a complete HTML document styled for Swing's [javax.swing.JEditorPane]. */
fun helpTopicHtml(topic: HelpTopic, colors: HelpColors): String = """
    <html>
    <head>
    <style type="text/css">
      body {
        font-family: sans-serif;
        font-size: 13px;
        line-height: 1.45;
        color: ${colors.foreground};
        background-color: ${colors.background};
        margin: 18px 24px 28px 24px;
      }
      .breadcrumb {
        font-size: 11px;
        color: ${colors.muted};
        margin-bottom: 4px;
      }
      h1 {
        font-size: 20px;
        margin: 2px 0 6px 0;
        color: ${colors.foreground};
      }
      .summary {
        font-size: 13px;
        color: ${colors.muted};
        margin: 0 0 14px 0;
        padding-bottom: 10px;
        border-bottom: 1px solid ${colors.border};
      }
      h2 {
        font-size: 15px;
        margin: 16px 0 6px 0;
        color: ${colors.foreground};
      }
      p {
        margin: 6px 0 8px 0;
      }
      ul, ol {
        margin: 4px 0 10px 22px;
        padding: 0;
      }
      li {
        margin: 3px 0;
      }
      code {
        font-family: monospace;
        font-size: 12px;
        background-color: ${colors.codeBg};
        padding: 1px 4px;
      }
      table {
        border-collapse: collapse;
        width: 100%;
        margin: 8px 0 12px 0;
      }
      th {
        text-align: left;
        font-size: 12px;
        background-color: ${colors.tableHeaderBg};
        border: 1px solid ${colors.border};
        padding: 5px 8px;
      }
      td {
        font-size: 12px;
        border: 1px solid ${colors.border};
        padding: 5px 8px;
        vertical-align: top;
      }
      .tip {
        background-color: ${colors.cardBg};
        border: 1px solid ${colors.border};
        border-left: 3px solid ${colors.accent};
        padding: 8px 12px;
        margin: 12px 0;
      }
    </style>
    </head>
    <body>
      <div class="breadcrumb">My Air Help &nbsp;&rsaquo;&nbsp; ${escapeHtml(topic.category.label)}</div>
      <h1>${escapeHtml(topic.title)}</h1>
      <div class="summary">${escapeHtml(topic.summary)}</div>
      ${topic.bodyHtml}
    </body>
    </html>
""".trimIndent()

private fun escapeHtml(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
