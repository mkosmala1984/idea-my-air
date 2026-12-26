package dev.myair.actions

import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText

/** What became of a branch: commits its upstream (else its base) lacks, and the merge into its base that holds its tip. */
data class BranchFate(val unpushed: Int, val merged: Merged?) {
    /** [sha]: the merge commit; [pr]: the number its subject names as `(pull request #<n>)`. */
    data class Merged(val sha: String, val pr: Int?)
}

/** A git repository as the worktree popup needs it. */
data class GitRepo(val mainRoot: Path, val branches: List<String>, val default: String)

/**
 * A file of [GitState.changes]; [path] is relative to [GitState.root]. A binary file counts no lines. [stage]: how far
 * its change has gone.
 */
data class FileChange(val path: String, val kind: Kind, val added: Int, val removed: Int, val stage: Stage) {
    enum class Kind { ADDED, MODIFIED, DELETED, UNTRACKED }

    /**
     * [UNCOMMITTED]: the work tree differs from HEAD (untracked files too); [COMMITTED]: committed, but HEAD's upstream
     * does not have it (a branch without an upstream, or whose upstream is gone, has nothing pushed); [PUSHED]: the rest.
     */
    enum class Stage { UNCOMMITTED, COMMITTED, PUSHED }
}

/**
 * The work tree of a folder against its base. [branch]: the checked-out branch, or `detached at <sha7>`; [root]: the
 * work tree root. [base]: the base stored for the branch ([baseStored]), else the default branch; null without commits
 * and when no default branch can be told. [changes]: the files changed since the merge base of [base] and HEAD,
 * untracked ones included; null exactly when [problem] says why they cannot be read. [mergeBase] is null then and
 * without commits. [uncommitted]: the files the work tree changed since HEAD, untracked ones included, counted against
 * HEAD; null exactly when [changes] is.
 */
data class GitState(
    val branch: String, val detached: Boolean, val root: Path, val base: String?, val baseStored: Boolean,
    val mergeBase: String?, val changes: List<FileChange>?, val uncommitted: List<FileChange>?, val problem: String?,
) {
    val added get() = changes.orEmpty().sumOf { it.added }
    val removed get() = changes.orEmpty().sumOf { it.removed }
}

/** Lines as `git diff --numstat` counts them; a NUL in the first 8000 bytes makes a file binary, as for git. */
fun lineCount(bytes: ByteArray): Int {
    if ((0 until minOf(bytes.size, 8000)).any { bytes[it] == 0.toByte() }) return 0
    val newline = '\n'.code.toByte()
    return bytes.count { it == newline } + if (bytes.isNotEmpty() && bytes.last() != newline) 1 else 0
}

/** A commit of a branch since its merge base with the base; [pushed]: the branch's upstream has it. */
data class Commit(val sha: String, val subject: String, val pushed: Boolean)

/** The size of a git range `<start>..<end>`: its [commits] and the [files] `git diff` of it names. */
data class RangeSize(val commits: Int, val files: Int)

/** A `git` run that ended with an exit code its caller did not expect; the message carries git's stderr. */
class GitFailure(message: String) : IllegalStateException(message)

/** Outcome of a safe `git pull --ff-only` in an existing worktree. */
enum class PullOutcome {
    UPDATED,
    UP_TO_DATE,
    SKIPPED_DIRTY,
    SKIPPED_NO_UPSTREAM,
    FAILED_DIVERGED,
}

/** Result of [Git.pullFastForward]: [outcome] and an optional short [detail] (commit range or skip/error reason). */
data class PullResult(val outcome: PullOutcome, val detail: String? = null)

/** Runs the `git` on PATH; any exit code outside `ok` throws [GitFailure] with git's stderr. */
object Git {
    /** For a command that answers from git's own files: one that takes longer hangs. */
    private val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(60)

    /** For one that writes a whole work tree or goes over the network: checking out 10,000 files takes 40 s on an idle disk. */
    private val LONG_TIMEOUT: Duration = Duration.ofMinutes(10)

    // Dedicated daemon pool for pipe I/O so blocking reads/writes never starve ForkJoinPool.commonPool().
    private val PIPES = Executors.newCachedThreadPool { Thread(it, "git io").apply { isDaemon = true } }

    fun run(dir: Path, vararg args: String, input: String? = null, ok: Set<Int> = setOf(0), timeout: Duration = DEFAULT_TIMEOUT): String =
        bytes(dir, *args, input = input, ok = ok, timeout = timeout).toString(Charsets.UTF_8)

    fun bytes(dir: Path, vararg args: String, input: String? = null, ok: Set<Int> = setOf(0), timeout: Duration = DEFAULT_TIMEOUT): ByteArray =
        exec(dir, args.toList(), input, ok, timeout).stdout

    private class ExecResult(val exit: Int, val stdout: ByteArray)

    private fun exec(dir: Path, args: List<String>, input: String?, ok: Set<Int>, timeout: Duration): ExecResult {
        val builder = ProcessBuilder(listOf("git") + args).directory(dir.toFile()).apply {
            environment()["GIT_TERMINAL_PROMPT"] = "0"
            environment()["GCM_INTERACTIVE"] = "never"
        }
        val command = "git ${args.joinToString(" ")}"
        val deadline = System.nanoTime() + timeout.toNanos()
        val process = builder.start()
        try {
            val stdout = CompletableFuture.supplyAsync({ process.inputStream.use { it.readAllBytes() } }, PIPES)
            val stderr = CompletableFuture.supplyAsync({ process.errorStream.use { it.readAllBytes().toString(Charsets.UTF_8) } }, PIPES)
            // Written apart from the stdout read: git may fill its stdout pipe before it has read all of a large input.
            val stdin = if (input != null) {
                CompletableFuture.runAsync({ process.outputStream.use { it.write(input.toByteArray()) } }, PIPES)
            } else {
                process.outputStream.close()
                null
            }
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                killTree(process)
                throw GitFailure("$command timed out after $timeout in $dir")
            }
            val exit = process.exitValue()
            // Check exit code before stdin.get(): if git exited early with an error, writing stdin may fail with Broken pipe.
            if (exit !in ok) {
                val err = awaitPipe(stderr, deadline, process, command, dir, timeout).trim()
                if (!stdout.isDone || stdin?.isDone == false) killTree(process)
                throw GitFailure("$command failed in $dir (exit $exit):\n$err")
            }
            if (stdin != null) awaitPipe(stdin, deadline, process, command, dir, timeout)
            val out = awaitPipe(stdout, deadline, process, command, dir, timeout)
            awaitPipe(stderr, deadline, process, command, dir, timeout)
            return ExecResult(exit, out)
        } catch (e: InterruptedException) {
            killTree(process)
            Thread.currentThread().interrupt()
            throw e
        } catch (e: Throwable) {
            killTree(process)
            throw e
        }
    }

    /** Waits for a pipe future up to [deadline] (with a short post-exit grace), killing lingering descendants if a pipe stays open. */
    private fun <T> awaitPipe(future: CompletableFuture<T>, deadline: Long, process: Process, command: String, dir: Path, timeout: Duration): T {
        val waitMs = maxOf(PIPE_DRAIN_GRACE_MS, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))
        return try {
            future.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            killTree(process)
            throw GitFailure("$command timed out after $timeout in $dir")
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private const val PIPE_DRAIN_GRACE_MS = 1_000L

    private fun killTree(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    /** The root of the main checkout, also when [dir] is inside a linked worktree. */
    fun mainRoot(dir: Path): Path = Path.of(run(dir, "rev-parse", "--path-format=absolute", "--git-common-dir").trim()).parent

    /** The names of the remotes of the repository of [root]. */
    fun remotes(root: Path): List<String> = run(root, "remote").lines().filter { it.isNotEmpty() }

    /** The fetch URL of [remote] in the repository of [dir], or null when [dir] is outside a repository or lacks [remote]. */
    fun remoteUrl(dir: Path, remote: String = "origin"): String? =
        if (!inRepo(dir)) null
        else run(dir, "remote", "get-url", remote, ok = setOf(0, 2)).trim().ifEmpty { null }

    /** Fetches [branch] from [remote] into its remote-tracking ref. */
    fun fetchBranch(mainRoot: Path, branch: String, remote: String = "origin") {
        require(!branch.startsWith("-")) { "invalid branch name: $branch" }
        run(mainRoot, "fetch", "--", remote, branch, timeout = LONG_TIMEOUT)
    }

    /** Fetches [remote] (with `--prune` when [prune] is true). Returns false when [remote] is not configured. */
    fun fetchRemote(mainRoot: Path, remote: String = "origin", prune: Boolean = true): Boolean {
        if (remote !in remotes(mainRoot)) return false
        if (prune) run(mainRoot, "fetch", "--prune", "--", remote, timeout = LONG_TIMEOUT)
        else run(mainRoot, "fetch", "--", remote, timeout = LONG_TIMEOUT)
        return true
    }

    /**
     * Safely fast-forwards the checked-out branch in [worktreeDir] from its upstream (`git pull --ff-only`).
     * Never modifies a dirty worktree or creates a merge commit; returns a structured [PullResult] instead of throwing
     * when skipped or diverged.
     */
    fun pullFastForward(worktreeDir: Path): PullResult {
        if (!isClean(worktreeDir)) return PullResult(PullOutcome.SKIPPED_DIRTY, "Worktree has uncommitted changes")
        val branch = run(worktreeDir, "branch", "--show-current").trim().ifEmpty { null }
            ?: return PullResult(PullOutcome.SKIPPED_NO_UPSTREAM, "Detached HEAD")
        val upstream = upstreamOf(worktreeDir, branch)
            ?: return PullResult(PullOutcome.SKIPPED_NO_UPSTREAM, "Branch $branch has no upstream")
        val before = run(worktreeDir, "rev-parse", "HEAD").trim()
        return try {
            run(worktreeDir, "pull", "--ff-only", timeout = LONG_TIMEOUT)
            val after = run(worktreeDir, "rev-parse", "HEAD").trim()
            if (after == before) PullResult(PullOutcome.UP_TO_DATE, upstream)
            else PullResult(PullOutcome.UPDATED, "${before.take(7)}..${after.take(7)}")
        } catch (e: GitFailure) {
            PullResult(PullOutcome.FAILED_DIVERGED, e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: e.message)
        }
    }

    /** Whether [name] is a valid git branch name (and not a flag starting with `-`). */
    fun isValidBranchName(dir: Path, name: String): Boolean {
        if (name.isBlank() || name.startsWith("-")) return false
        return run(dir, "check-ref-format", "--branch", name, ok = setOf(0, 1, 128)).isNotBlank()
    }

    /**
     * Fast-forwards local [branch] to [remoteRef] when [branch] exists locally, is not checked out in any worktree,
     * and [branch] is an ancestor of [remoteRef]. Leaves diverged or checked-out branches untouched.
     */
    fun fastForwardIfUnused(mainRoot: Path, branch: String, remoteRef: String): Boolean {
        if (!isBranch(mainRoot, branch) || !isCommit(mainRoot, remoteRef)) return false
        if (worktrees(mainRoot).any { it.branch == branch }) return false
        if (!isAncestor(mainRoot, "refs/heads/$branch", remoteRef)) return false
        val localSha = run(mainRoot, "rev-parse", "refs/heads/$branch^{commit}").trim()
        val remoteSha = run(mainRoot, "rev-parse", "$remoteRef^{commit}").trim()
        if (localSha == remoteSha) return false
        run(mainRoot, "branch", "-f", "--", branch, remoteRef)
        return true
    }

    fun repo(dir: Path): GitRepo {
        check(dir.isDirectory()) { "$dir is not a directory." }
        val root = mainRoot(dir)
        val local = parseBranches(run(root, "for-each-ref", "--format=%(refname)", "refs/heads"))
        val remote = parseBranches(run(root, "for-each-ref", "--format=%(refname)", "refs/remotes"))
        val originHead = run(root, "for-each-ref", "--format=%(symref:short)", "refs/remotes/origin/HEAD").trim().ifEmpty { null }
        return GitRepo(root, local + remote, defaultBranch(remotes(root), originHead, local))
    }

    /**
     * The work tree of [dir] against [against], else against its base ([baseOf]); null when neither [dir] nor a folder
     * above it has a `.git`. Any other failure throws: git's exit code 128 means every kind of fatal error, not only "no repository".
     */
    fun state(dir: Path, against: String? = null): GitState? {
        if (!inRepo(dir)) return null
        check(run(dir, "rev-parse", "--is-inside-work-tree").trim() == "true") { "$dir is not in a work tree" }
        val root = Path.of(run(dir, "rev-parse", "--show-toplevel").trim())
        val current = run(root, "branch", "--show-current").trim().ifEmpty { null }
        // A repository without commits has no HEAD to diff against: all its files are untracked.
        if (!isCommit(root, "HEAD")) return untracked(root).let { GitState(checkNotNull(current), false, root, null, false, null, it, it, null) }
        val branch = current ?: ("detached at " + run(root, "rev-parse", "--short=7", "HEAD").trim())
        val stored = current?.let { storedBase(root, it) }
        fun problem(base: String?, problem: String) = GitState(branch, current == null, root, base, stored != null, null, null, null, problem)
        // defaultBranch throws when the repository names no default; the branch row stays, the reason goes to Changes.
        val base = against ?: runCatching { baseFrom(root, stored) }.getOrElse { return problem(null, it.message.orEmpty()) }
        if (!isCommit(root, base)) return problem(base, "Base $base no longer exists")
        // merge-base exits 1, saying nothing, when the two share no commit.
        val mergeBase = run(root, "merge-base", base, "HEAD", ok = setOf(0, 1)).trim().ifEmpty { return problem(base, "Base $base shares no history with $branch") }
        val untracked = untracked(root)
        val uncommitted = diffed(root, listOf("HEAD")) { FileChange.Stage.UNCOMMITTED }
        val changes = tracked(root, mergeBase, stages(root, current, uncommitted.mapTo(HashSet()) { it.path })) + untracked
        return GitState(branch, current == null, root, base, stored != null, mergeBase, changes, uncommitted + untracked, null)
    }

    /**
     * The base of the branch checked out in the work tree [root], as [state] counts changes against it: the one stored
     * for the branch, else the default branch, which throws when the repository names none.
     */
    fun baseOf(root: Path): String =
        baseFrom(root, run(root, "branch", "--show-current").trim().ifEmpty { null }?.let { storedBase(root, it) })

    private fun baseFrom(root: Path, stored: String?) = stored ?: repo(root).default

    private fun inRepo(dir: Path) = generateSequence(dir.toAbsolutePath()) { it.parent }.any { it.resolve(".git").exists() }

    /** The root of the work tree [dir] is in; null when neither [dir] nor a folder above it has a `.git`. */
    fun root(dir: Path): Path? = if (inRepo(dir)) Path.of(run(dir, "rev-parse", "--show-toplevel").trim()) else null

    /** The [root] of a work tree and the [branch] checked out there, null on a detached HEAD. */
    data class Head(val root: Path, val branch: String?)

    /**
     * The work tree [dir] lies in and its branch, read from its HEAD file without running git, so a refresh can ask it
     * for every session and row; null outside a repository and for a folder gone, which would otherwise read the
     * repository above it (a removed worktree, its main checkout's). A linked worktree's `.git` is a file naming its git dir;
     * with that gone, as after a removal that stopped half way or a main checkout that moved, git calls it no repository.
     */
    fun head(dir: Path): Head? {
        val dotGit = dotGit(dir) ?: return null
        val head = try { gitDirOf(dotGit).resolve("HEAD").readText().trim() } catch (_: NoSuchFileException) { return null }
        return Head(dotGit.parent, if (head.startsWith(BRANCH_REF)) head.removePrefix(BRANCH_REF) else null)
    }

    /** The `.git` of the work tree [dir] lies in; null as for [head]. */
    private fun dotGit(dir: Path): Path? =
        if (!dir.exists()) null else generateSequence(dir.toAbsolutePath()) { it.parent }.map { it.resolve(".git") }.firstOrNull { it.exists() }

    /**
     * The git dir of the work tree [dir] lies in and its common dir, which holds the refs: the git dir itself in a main
     * checkout, the one its `commondir` names in a linked worktree. Read from files; null as for [head].
     */
    fun gitDirs(dir: Path): Pair<Path, Path>? {
        val gitDir = gitDirOf(dotGit(dir) ?: return null)
        val common = gitDir.resolve("commondir").takeIf { it.exists() }?.let { gitDir.resolve(it.readText().trim()).normalize() }
        return gitDir to (common ?: gitDir)
    }

    /** The main checkout (or the bare repository) the work tree of [dir] is linked to; null in a main checkout. Read from files. */
    fun linkedTo(dir: Path): Path? {
        val (gitDir, common) = gitDirs(dir) ?: return null
        return if (gitDir == common) null else if (common.fileName.toString() == ".git") common.parent else common
    }

    /** The git dir of a `.git`: itself, or the one a linked worktree's `.git` file names. */
    private fun gitDirOf(dotGit: Path): Path = if (dotGit.isDirectory()) dotGit else dotGit.readText().trim().let {
        check(it.startsWith(GITDIR)) { "$dotGit does not name a git dir: $it" }
        dotGit.parent.resolve(it.removePrefix(GITDIR))
    }

    /**
     * The main checkout of the work tree root [dir], as [mainRoot] gives it but read from the files git keeps, so callable on
     * the EDT: [dir] itself, or for a linked worktree the parent of the common dir its git dir's `commondir` names.
     */
    fun mainCheckout(dir: Path): Path {
        val gitDir = gitDirOf(dir.resolve(".git"))
        if (gitDir == dir.resolve(".git")) return dir
        return gitDir.resolve(gitDir.resolve("commondir").readText().trim()).normalize().parent
    }

    /** The branch [head] reads; null outside a repository and on a detached HEAD. */
    fun headBranch(dir: Path): String? = head(dir)?.branch

    private const val GITDIR = "gitdir: "
    private const val BRANCH_REF = "ref: refs/heads/"

    /** [currentBranch] of [dir]; null when neither [dir] nor a folder above it has a `.git`. */
    fun branchOf(dir: Path): String? = if (inRepo(dir)) currentBranch(dir) else null

    /**
     * Every local and remote branch of [dir] but [branch] and its remote copies, the likeliest bases of [branch] first
     * ([nearestBases]; without [keepContaining] none that holds every commit of HEAD); a base that moved on since [branch] forked
     * from it is among them (`%(ahead-behind)` needs git 2.41).
     */
    fun nearestBases(dir: Path, branch: String, keepContaining: Boolean): List<String> =
        nearestBases(run(dir, "for-each-ref", "--sort=-committerdate", "--format=%(refname) %(ahead-behind:HEAD)", "refs/heads", "refs/remotes"), branch, keepContaining)

    /** The commits and files of [range] (`<start>..<end>`); names are read NUL-separated, as any character may be in one. */
    fun rangeSize(root: Path, range: String): RangeSize = RangeSize(
        run(root, "rev-list", "--count", range).trim().toInt(),
        nulSeparated(run(root, "diff", "--name-only", "-z", range)).size,
    )

    /** [path], relative to [root], as it was in [commit]. */
    fun show(root: Path, commit: String, path: String): ByteArray = bytes(root, "show", "$commit:$path")

    /**
     * What became of [branch] in the repository of [root]; null when `refs/heads/<branch>` is missing or the branch is
     * its own base (the base is the branch or its upstream), where neither question makes sense.
     *
     * Also checks other remote-tracking branches containing [branch]'s tip (e.g. when a PR was merged into a non-default
     * branch and its remote branch was deleted), reporting 0 unpushed commits and any PR merge found there.
     */
    fun branchFate(root: Path, branch: String): BranchFate? {
        val ref = "refs/heads/$branch"
        if (!isCommit(root, ref)) return null
        // A base that cannot be told (no default branch, a stored base since pruned) leaves the branch without a fate, as a
        // missing ref does, rather than failing the facts of every session of the work tree.
        val base = runCatching { baseFrom(root, storedBase(root, branch)) }.getOrNull()?.takeIf { isCommit(root, it) } ?: return null
        val upstream = run(root, "for-each-ref", "--format=%(upstream:short)", ref).trim().ifEmpty { null }?.takeIf { isCommit(root, it) }
        if (base == branch || base == upstream) return null
        val tip = run(root, "rev-parse", "$ref^{commit}").trim()
        val mergedInBase = merged(root, tip, base)
        if (mergedInBase != null) return BranchFate(0, mergedInBase)
        val containingRemotes = remoteRefsContaining(root, tip, exclude = upstream)
        if (containingRemotes.isNotEmpty()) {
            val mergedInRemote = containingRemotes.firstNotNullOfOrNull { merged(root, tip, it) }
            return BranchFate(0, mergedInRemote)
        }
        val unpushed = run(root, "--no-optional-locks", "rev-list", "--count", "${upstream ?: base}..$tip").trim().toInt()
        return BranchFate(unpushed, null)
    }

    /** Remote-tracking branches (excluding symbolic refs like `origin/HEAD` and [exclude]) whose history contains [tip]. */
    private fun remoteRefsContaining(root: Path, tip: String, exclude: String?): List<String> =
        run(root, "--no-optional-locks", "for-each-ref", "--contains", tip, "--format=%(refname:short)%09%(symref)", "refs/remotes")
            .lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 2)
                val name = parts[0].trim()
                val symref = parts.getOrElse(1) { "" }.trim()
                name.takeIf { it.isNotEmpty() && symref.isEmpty() && it != exclude }
            }
            .toList()

    /**
     * The merge of [base]'s first-parent history whose second parent holds [tip] and whose first does not: the oldest
     * first-parent merge descending from [tip], checked, so a busy base costs one walk rather than a process per merge.
     */
    private fun merged(root: Path, tip: String, base: String): BranchFate.Merged? {
        if (!isAncestor(root, tip, base)) return null
        val sha = run(root, "--no-optional-locks", "rev-list", "--first-parent", "--merges", "--ancestry-path", "--reverse", "$tip..$base")
            .lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val (parents, subject) = run(root, "--no-optional-locks", "log", "-1", "--format=%P%x1f%s", sha).trim().split('\u001f', limit = 2)
        val (first, second) = parents.split(' ')
        if (!isAncestor(root, tip, second) || isAncestor(root, tip, first)) return null
        return BranchFate.Merged(sha, PULL_REQUEST.find(subject)?.groupValues?.get(1)?.toInt())
    }

    /** Resolves [ref] to its full commit SHA, throwing [GitFailure] when it does not name a commit. */
    fun resolveCommit(dir: Path, ref: String): String = run(dir, "rev-parse", "--verify", "$ref^{commit}").trim()

    /** Whether [commit] and [of] both name commits and [commit] is an ancestor of [of]. */
    fun isAncestorRef(root: Path, commit: String, of: String): Boolean =
        isCommit(root, commit) && isCommit(root, of) && isAncestor(root, commit, of)

    /** Commits reachable from local [branch] that [base] lacks; null when either does not name a commit. */
    fun commitsAhead(root: Path, branch: String, base: String): Int? {
        val ref = "refs/heads/$branch"
        if (!isCommit(root, ref) || !isCommit(root, base)) return null
        return run(root, "--no-optional-locks", "rev-list", "--count", "$base..$ref").trim().toInt()
    }

    /** `merge-base --is-ancestor` answers by exit code alone: 0 yes, 1 no, anything else is a failure. */
    private fun isAncestor(root: Path, commit: String, of: String): Boolean =
        exec(root, listOf("merge-base", "--is-ancestor", commit, of), input = null, ok = setOf(0, 1), timeout = DEFAULT_TIMEOUT).exit == 0

    private val PULL_REQUEST = Regex("""\(pull request #(\d+)\)""")

    /** The files of the work tree [root] that differ from HEAD, untracked ones included, as absolute paths. */
    fun uncommitted(root: Path): Set<Path> =
        nulSeparated(run(root, "--no-optional-locks", "status", "--porcelain", "-z", "--untracked-files=all", "--no-renames"))
            .map { root.resolve(it.substring(3)).normalize() }.toSet()

    /**
     * Old-side line ranges, by repository-relative path, of `git diff -U0 <from>` (work tree included); a pure insertion
     * after line a is a..a. Null when [from] is no commit or not an ancestor of HEAD, as after a rebase, whose diff
     * would mix in the changes of the branch's base.
     */
    fun changedLines(root: Path, from: String): Map<String, List<IntRange>>? {
        if (!isCommit(root, from) || !isAncestor(root, from, "HEAD")) return null
        val result = mutableMapOf<String, MutableList<IntRange>>()
        var file: String? = null
        var header = false
        for (line in run(root, "-c", "core.quotepath=false", "--no-optional-locks", "diff", "-U0", "--no-renames", "--no-color", "--no-prefix", from).lines()) {
            // Only the lines between `diff --git` and the first hunk are headers; a removed line may itself read `--- x`.
            if (line.startsWith("diff --git ")) { header = true; file = null }
            else if (header && line.startsWith("--- ")) file = headerPath(line)
            else if (header && line.startsWith("+++ ")) { if (file == null) file = headerPath(line) }
            else HUNK.matchEntire(line)?.let { m ->
                header = false
                val a = m.groupValues[1].toInt()
                val b = m.groupValues[2].ifEmpty { "1" }.toInt()
                result.getOrPut(checkNotNull(file) { "hunk before a file in git diff" }) { mutableListOf() }.add(a..maxOf(a, a + b - 1))
            }
        }
        return result
    }

    /** The path of a `---`/`+++` header [line]: git ends a name with a space by a TAB and still quotes one with `"` or control characters. */
    internal fun headerPath(line: String): String? {
        check(line[4] != '"') { "git quoted a path in diff header: $line" }
        return line.substring(4).removeSuffix("\t").takeIf { it != "/dev/null" }
    }

    private val HUNK = Regex("""@@ -(\d+)(?:,(\d+))? \+\d+(?:,\d+)? @@.*""")

    /**
     * Commits HEAD has and [from] lacks; null when [from] is no commit or not an ancestor of HEAD, as after a rebase, which
     * keeps the old commit in the reflog but out of the history.
     */
    fun commitsBetween(root: Path, from: String): Int? =
        if (isCommit(root, from) && isAncestor(root, from, "HEAD")) run(root, "--no-optional-locks", "rev-list", "--count", "$from..HEAD").trim().toInt() else null

    private fun isCommit(root: Path, ref: String) = run(root, "rev-parse", "--verify", "-q", "$ref^{commit}", ok = setOf(0, 1)).isNotBlank()

    /**
     * Tracked files changed in the work tree since [mergeBase]; renames are a deletion and an addition. One `git diff`
     * gives both the status (`--raw`: `:<modes> <shas> <status>`, then the path) and the counts (`--numstat`), so a
     * file the session writes meanwhile cannot be in one list and not the other.
     */
    private fun tracked(root: Path, mergeBase: String, stage: (String) -> FileChange.Stage) = diffed(root, listOf(mergeBase), stage)

    /** The files `git diff` of [revisions] names, with their kinds and line counts, as [tracked] reads them. */
    private fun diffed(root: Path, revisions: List<String>, stage: (String) -> FileChange.Stage): List<FileChange> {
        // --no-optional-locks does not keep `diff` from writing a refreshed index, which claude's git may be about to lock.
        val entries = nulSeparated(run(root, "--no-optional-locks", "-c", "diff.autoRefreshIndex=false", "diff", "--no-renames", "--raw", "--numstat", "-z", *revisions.toTypedArray()))
        // Raw entries take two fields each, a meta line and a path that may itself start with ':'.
        var raw = 0
        while (raw < entries.size && entries[raw].startsWith(":")) raw += 2
        val kinds = entries.take(raw).chunked(2).associate { (meta, path) -> path to kindOf(meta.substringAfterLast(' ')) }
        return entries.drop(raw).map { line ->
            val (added, removed, path) = line.split('\t', limit = 3)
            FileChange(path, kinds.getValue(path), lines(added), lines(removed), stage(path))
        }.sortedBy { it.path }
    }

    /**
     * The [FileChange.Stage] of a tracked path of the work tree [root] on [branch] (null: detached): uncommitted when it
     * is one of [uncommitted], the paths that differ from HEAD, else pushed unless it changed in the commits HEAD has and its upstream lacks
     * (`<upstream>...HEAD`: since their merge base, so commits the upstream got meanwhile do not count).
     */
    private fun stages(root: Path, branch: String?, uncommitted: Set<String>): (String) -> FileChange.Stage {
        val upstream = upstreamOf(root, branch)
        val unpushed = upstream?.let { nulSeparated(run(root, "diff", "--no-renames", "--name-only", "-z", "$it...HEAD")).toSet() }
        return { path ->
            when {
                path in uncommitted -> FileChange.Stage.UNCOMMITTED
                unpushed == null || path in unpushed -> FileChange.Stage.COMMITTED
                else -> FileChange.Stage.PUSHED
            }
        }
    }

    /** The upstream of [branch] (null: detached) when it has one that names a commit. */
    private fun upstreamOf(root: Path, branch: String?) =
        branch?.let { run(root, "for-each-ref", "--format=%(upstream)", "refs/heads/$it").trim().ifEmpty { null } }?.takeIf { isCommit(root, it) }

    /**
     * The commits HEAD of the work tree [root] on [branch] (null: detached) has and [mergeBase] lacks, the newest first;
     * pushed as [stages] counts files: those its upstream has, none without one.
     */
    fun commits(root: Path, mergeBase: String, branch: String?): List<Commit> {
        val unpushed = upstreamOf(root, branch)?.let { run(root, "--no-optional-locks", "rev-list", "$it..HEAD").lines().filter(String::isNotEmpty).toSet() }
        return nulSeparated(run(root, "--no-optional-locks", "log", "-z", "--format=%H%x1f%s", "$mergeBase..HEAD")).map {
            val (sha, subject) = it.split('\u001f', limit = 2)
            Commit(sha, subject, unpushed != null && sha !in unpushed)
        }
    }

    /** The files [commit] changed against its first parent; [stage] for each of them. */
    fun commitChanges(root: Path, commit: String, stage: FileChange.Stage): List<FileChange> = diffed(root, listOf("$commit^", commit)) { stage }

    /** What the work tree changed since HEAD in its tracked [files]: the lines [added] and [removed]. */
    data class UncommittedLines(val files: Int, val added: Int, val removed: Int)

    /** The [UncommittedLines] of the work tree [root], untracked files left out; null before the first commit. */
    fun uncommittedLines(root: Path): UncommittedLines? {
        if (!isCommit(root, "HEAD")) return null
        val changes = diffed(root, listOf("HEAD")) { FileChange.Stage.UNCOMMITTED }
        return UncommittedLines(changes.size, changes.sumOf { it.added }, changes.sumOf { it.removed })
    }

    /** The short name of the commit checked out in [dir]. */
    fun shortHead(dir: Path): String = run(dir, "rev-parse", "--short=7", "HEAD").trim()

    private fun kindOf(status: String) = when (status) {
        "A" -> FileChange.Kind.ADDED
        "M", "T", "U" -> FileChange.Kind.MODIFIED
        "D" -> FileChange.Kind.DELETED
        else -> error("unexpected git diff status $status")
    }

    /**
     * Untracked files, without the nested repositories and worktrees `ls-files` names as `dir/`; anything but a regular
     * file (a symlink to a folder, a broken one) counts no lines.
     */
    private fun untracked(root: Path) = nulSeparated(run(root, "ls-files", "-z", "--others", "--exclude-standard")).filterNot { it.endsWith("/") }.sorted()
        .map { FileChange(it, FileChange.Kind.UNTRACKED, root.resolve(it).let { file -> if (file.isRegularFile()) lineCount(file.readBytes()) else 0 }, 0, FileChange.Stage.UNCOMMITTED) }

    /** `-z` output: every entry ends with a NUL. */
    private fun nulSeparated(output: String) = output.split('\u0000').dropLast(1)

    /** The checked-out branch of [dir], or `detached at <sha7>`. */
    fun currentBranch(dir: Path) = run(dir, "branch", "--show-current").trim().ifEmpty { "detached at " + shortHead(dir) }

    /** A `--numstat` count; a binary file has `-` for both. */
    private fun lines(count: String) = if (count == "-") 0 else count.toInt()

    /**
     * Checks the local branch of [pick] out in a worktree and returns its path: [pick] itself, or for a remote branch its
     * local namesake, made to track it when there is none. The worktree is a new one at [path], or the linked one that
     * holds the branch already, taken as it is, when it is clean, unlocked and not [inUse]. When that one cannot be
     * taken, or the main checkout holds the branch, a new branch [fallback] off [pick] is checked out at [path] instead
     * ([addBranchWorktree]). No worktree is removed to free its branch: the ignored files in it would go too, unasked.
     */
    fun addWorktree(mainRoot: Path, path: Path, pick: String, fallback: String, inUse: (Path) -> Boolean): Path {
        val isLocal = isBranch(mainRoot, pick)
        val local = if (isLocal) pick else pick.removePrefix(remotes(mainRoot).single { pick.startsWith("$it/") } + "/")
        val worktrees = worktrees(mainRoot)
        val holder = worktrees.firstOrNull { it.branch == local }
        if (holder != null) {
            if (holder != worktrees.first() && !holder.locked && !inUse(holder.path) && isClean(holder.path)) return holder.path
            addBranchWorktree(mainRoot, path, fallback, pick)
            return path
        }
        if (isBranch(mainRoot, local)) checkOut(mainRoot, path, local)
        else run(mainRoot, "worktree", "add", "--track", "-b", local, path.toString(), pick, timeout = LONG_TIMEOUT)
        return path
    }

    /** A worktree at [path] on the local [branch], freed first from a worktree whose directory is gone; git refuses a branch checked out elsewhere. */
    fun checkOut(mainRoot: Path, path: Path, branch: String) {
        releaseMissing(mainRoot, branch)
        run(mainRoot, "worktree", "add", path.toString(), branch, timeout = LONG_TIMEOUT)
    }

    /**
     * Removes the linked worktree [tree] of [mainRoot] with its directory. Throws, removing nothing, when
     * [removalBlock] names a reason or the worktree holds more than [accepted] that is kept nowhere else
     * ([worktreeLosses]); there is no fallback.
     */
    fun removeWorktree(mainRoot: Path, tree: Worktree, accepted: WorktreeLosses = WorktreeLosses(), inUse: (Path) -> Boolean) {
        val all = worktrees(mainRoot)
        val listed = all.firstOrNull { it.path.normalize() == tree.path.normalize() && it.branch == tree.branch }
        checkNotNull(listed) { "${tree.path} is not a worktree of $mainRoot." }
        removalBlock(all, listed, inUse)?.let { error(it) }
        val losses = worktreeLosses(mainRoot, listed)
        val unasked = losses - accepted
        check(unasked.isEmpty) { "${listed.path} was not removed, as this would go with it: ${unasked.describe().joinToString("; ")}." }
        // git removes a tree with changes or submodules only when forced to; both are in accepted here.
        val force = if (losses.uncommitted.isEmpty() && losses.submodules.isEmpty()) emptyList() else listOf("--force")
        run(mainRoot, *(listOf("worktree", "remove") + force + listed.path.toString()).toTypedArray(), timeout = LONG_TIMEOUT)
    }

    /** The worktrees of the repository of [mainRoot], the main checkout first, those whose directory is gone too ([Worktree.prunableReason]). */
    fun listWorktrees(mainRoot: Path): List<Worktree> = parseWorktrees(run(mainRoot, "worktree", "list", "--porcelain"))

    /** [listWorktrees] without those whose directory is gone. */
    fun worktrees(mainRoot: Path): List<Worktree> = listWorktrees(mainRoot).filter { it.prunableReason == null }

    /**
     * Drops what git keeps of the linked worktree at [path], whose directory is gone. One at a time, never `git worktree
     * prune`: a drive not mounted now looks like directories gone, and for a detached HEAD the record may be all that
     * still names its commits.
     */
    fun forgetWorktree(mainRoot: Path, path: Path) {
        check(!path.exists()) { "$path still exists." }
        // git compares the argument with the path as it stored it, with '/', and only then resolves it, which fails when the parent is gone too.
        run(mainRoot, "worktree", "remove", path.invariantSeparatorsPathString)
    }

    /** Frees [branch] from the worktree that still holds it though its directory is gone, if any; git checks it out nowhere else until then. */
    private fun releaseMissing(mainRoot: Path, branch: String) =
        listWorktrees(mainRoot).filter { it.branch == branch && it.prunableReason != null }.forEach { forgetWorktree(mainRoot, it.path) }

    /** How many commits [head] reaches that no branch, remote branch or tag of the repository of [mainRoot] does. */
    fun strandedCommits(mainRoot: Path, head: String): Int =
        run(mainRoot, "rev-list", "--count", head, "--not", "--branches", "--remotes", "--tags").trim().toInt()

    /** The submodules that the work tree [root] checked out, by the name their git dirs have in its own. */
    fun submodules(root: Path): List<String> {
        val modules = checkNotNull(gitDirs(root)) { "no work tree at $root" }.first.resolve("modules")
        return if (modules.isDirectory()) modules.listDirectoryEntries().map { it.name }.sorted() else emptyList()
    }

    /**
     * Paths `git status` names, relative to the work tree's root with `/`, a folder's ending with it. [changed]: modified,
     * staged and untracked, submodules with new commits or changes too; [ignored]: a folder an ignore pattern matches is
     * one entry.
     */
    data class Status(val changed: List<String>, val ignored: List<String>)

    fun status(root: Path): Status {
        val (ignored, changed) = nulSeparated(
            run(
                root, "--no-optional-locks", "status", "--porcelain=v1", "-z", "--no-renames",
                "--untracked-files=all", "--ignored=matching", "--ignore-submodules=none",
            ),
        ).partition { it.startsWith("!! ") }
        return Status(changed.map { it.drop(3) }, ignored.map { it.drop(3) })
    }

    /**
     * Safely deletes local [branch] in [mainRoot] once it is no longer checked out anywhere and is proven merged.
     * Refuses protected branches, the repository's local default branch, any branch still checked out in a worktree,
     * and any branch not merged into `HEAD` or [base].
     */
    fun deleteMergedBranch(mainRoot: Path, branch: String, base: String? = null, protectedBranches: Set<String> = emptySet()) =
        deleteMergedBranch(mainRoot, branch, base, protectedBranches, knownDefaultLocal = null, knownWorktrees = null)

    fun deleteMergedBranch(
        mainRoot: Path,
        branch: String,
        base: String?,
        protectedBranches: Set<String>,
        knownDefaultLocal: String?,
        knownWorktrees: List<Worktree>?,
    ) {
        require(!branch.startsWith("-")) { "invalid branch name: $branch" }
        check(isBranch(mainRoot, branch)) { "Branch $branch does not exist in $mainRoot." }
        check(branch !in protectedBranches) { "Branch $branch is protected and cannot be deleted." }
        val defaultLocal = knownDefaultLocal ?: runCatching {
            val def = repo(mainRoot).default
            val remotes = remotes(mainRoot)
            remotes.firstOrNull { def.startsWith("$it/") }?.let { def.removePrefix("$it/") } ?: def
        }.getOrNull()
        check(branch != defaultLocal) { "Branch $branch is the repository's default branch and cannot be deleted." }
        val trees = knownWorktrees ?: listWorktrees(mainRoot)
        check(trees.none { it.branch == branch }) { "Branch $branch is still checked out in a worktree." }
        val ref = "refs/heads/$branch"
        // Prefer `git branch -d` (merged into HEAD or upstream). If HEAD is behind `base` (e.g. `origin/main`),
        // allow deleting only after proving `ref` is an ancestor of `base`.
        val refusal = try {
            run(mainRoot, "branch", "-d", "--", branch)
            return
        } catch (e: GitFailure) {
            e.message
        }
        val resolvedBase = base ?: storedBase(mainRoot, branch) ?: runCatching { repo(mainRoot).default }.getOrNull()
        if (resolvedBase != null && isAncestorRef(mainRoot, ref, resolvedBase)) {
            run(mainRoot, "branch", "-D", "--", branch)
            return
        }
        throw GitFailure("Refused to delete unmerged branch $branch: $refusal")
    }

    private fun isBranch(dir: Path, name: String) = run(dir, "rev-parse", "--verify", "-q", "refs/heads/$name", ok = setOf(0, 1)).isNotBlank()

    /** No modified, staged or untracked file; `git worktree remove` refuses any other tree. */
    fun isClean(dir: Path) = run(dir, "status", "--porcelain", "--untracked-files=all").isBlank()

    /**
     * A new [branch] off [base] checked out at [path], with [base] stored as its base; `--no-track` keeps a remote base
     * from becoming its upstream.
     */
    fun addBranchWorktree(mainRoot: Path, path: Path, branch: String, base: String) =
        addBranchWorktree(mainRoot, path, branch, base, base)

    /**
     * A new [branch] off [startPoint] checked out at [path], with [base] stored as its base; `--no-track` keeps a
     * remote base from becoming its upstream.
     */
    fun addBranchWorktree(mainRoot: Path, path: Path, branch: String, base: String, startPoint: String) {
        run(mainRoot, "worktree", "add", "--no-track", "-b", branch, path.toString(), startPoint, timeout = LONG_TIMEOUT)
        setBase(mainRoot, branch, base)
    }

    /** The ref [branch] is compared against, kept in the repository's config so it follows `git branch -m`. */
    fun setBase(dir: Path, branch: String, base: String) {
        run(dir, "config", baseKey(branch), base)
    }

    /** The base [setBase] stored for [branch]; null when none was. */
    fun storedBase(dir: Path, branch: String): String? = run(dir, "config", "--get", baseKey(branch), ok = setOf(0, 1)).trim().ifEmpty { null }

    private fun baseKey(branch: String) = "branch.$branch.myAirBase"

    /** Untracked files of [mainRoot] that match `.worktreeinclude` and are gitignored, as `claude --worktree` copies them. */
    fun includedFiles(mainRoot: Path): List<String> {
        val include = mainRoot.resolve(".worktreeinclude")
        if (!include.exists()) return emptyList()
        val matching = run(mainRoot, "ls-files", "-z", "--others", "--ignored", "--exclude-from=$include").split('\u0000').filter { it.isNotEmpty() }
        if (matching.isEmpty()) return emptyList()
        // check-ignore exits 1 when none of the paths is ignored.
        return run(mainRoot, "check-ignore", "-z", "--stdin", input = matching.joinToString("\u0000"), ok = setOf(0, 1))
            .split('\u0000').filter { it.isNotEmpty() }
    }

    /**
     * Number of stash entries in the repository of [dir] created on [branch] (or all stashes when [branch] is null).
     * Matches git's standard `WIP on <branch>:` / `On <branch>:` stash reflog subject format.
     */
    fun stashCount(dir: Path, branch: String? = null): Int {
        val lines = run(dir, "stash", "list", "--format=%gs", ok = setOf(0, 128))
            .lines()
            .filter { it.isNotBlank() }
        if (branch == null) return lines.size
        val prefixes = listOf("WIP on $branch:", "On $branch:")
        return lines.count { line -> prefixes.any { line.startsWith(it) } }
    }

    /**
     * Saves all modified, staged, and untracked changes in [dir] into a git stash with [message] and verifies the worktree
     * is clean afterward. Throws if [dir] has no changes to stash or remains dirty.
     */
    fun stashWorktree(dir: Path, message: String) {
        check(!isClean(dir)) { "$dir has no uncommitted changes to stash." }
        run(dir, "stash", "push", "--include-untracked", "-m", message, timeout = LONG_TIMEOUT)
        check(isClean(dir)) { "$dir still has uncommitted changes after stashing." }
    }

    /**
     * Concise text summary of uncommitted and untracked changes in [dir], bounded to [maxChars], for diff assessment.
     */
    fun uncommittedDiffExcerpt(dir: Path, maxChars: Int = 16_000): String {
        val sb = StringBuilder()
        fun appendCapped(section: String) {
            if (section.isBlank() || sb.length >= maxChars) return
            val remaining = maxChars - sb.length
            if (section.length <= remaining) sb.append(section)
            else sb.append(section, 0, remaining).append("\n... [truncated]")
        }
        val status = run(dir, "status", "--short", "--untracked-files=all").trimEnd()
        if (status.isNotEmpty()) {
            appendCapped("=== git status --short ===\n$status\n")
        }
        if (isCommit(dir, "HEAD")) {
            val stat = run(dir, "diff", "HEAD", "--stat").trimEnd()
            if (stat.isNotEmpty()) {
                appendCapped("\n=== git diff HEAD --stat ===\n$stat\n")
            }
            val diff = run(dir, "diff", "HEAD", "--unified=2").trimEnd()
            if (diff.isNotEmpty()) {
                appendCapped("\n=== git diff HEAD ===\n$diff\n")
            }
        }
        val untrackedFiles = nulSeparated(run(dir, "ls-files", "-z", "--others", "--exclude-standard"))
            .filterNot { it.endsWith("/") }
            .sorted()
        if (untrackedFiles.isNotEmpty() && sb.length < maxChars) {
            appendCapped("\n=== untracked files ===\n")
            for (rel in untrackedFiles.take(10)) {
                if (sb.length >= maxChars) break
                val file = dir.resolve(rel)
                if (!file.isRegularFile()) continue
                val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
                val isBinary = (0 until minOf(bytes.size, 8000)).any { bytes[it] == 0.toByte() }
                if (isBinary) {
                    appendCapped("--- $rel (binary, ${bytes.size} bytes) ---\n")
                } else {
                    val preview = bytes.toString(Charsets.UTF_8).take(1500)
                    appendCapped("--- $rel ---\n$preview\n")
                }
            }
        }
        return sb.toString().trim()
    }
}
