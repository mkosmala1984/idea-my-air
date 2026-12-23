package dev.myair.actions

import dev.myair.actions.FileChange.Stage.COMMITTED
import dev.myair.actions.FileChange.Stage.PUSHED
import dev.myair.actions.FileChange.Stage.UNCOMMITTED
import dev.myair.service.gitWorktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Runs the real `git` on PATH against repositories in a temp directory. */
class GitTest {
    @TempDir
    lateinit var dir: Path

    private fun git(repo: Path, vararg args: String) = Git.run(repo, "-c", "user.name=t", "-c", "user.email=t@t", *args).trim()

    private fun init(name: String): Path = dir.resolve(name).createDirectories().also {
        git(it, "init", "-b", "main")
        git(it, "commit", "--allow-empty", "-m", "first")
    }

    /** A clone of a repository that has `main` and `feature`, so it carries `origin/HEAD`. */
    private fun clone(): Path {
        val upstream = init("upstream")
        git(upstream, "branch", "feature")
        git(dir, "clone", upstream.toString(), "clone")
        return dir.resolve("clone")
    }

    @Test
    fun `a clone lists local and remote branches and defaults to origin HEAD`() {
        val repo = Git.repo(clone())
        assertEquals(listOf("main", "origin/feature", "origin/main"), repo.branches)
        assertEquals("origin/main", repo.default)
    }

    @Test
    fun `a repository without origin defaults to its local main`() {
        val repo = init("plain")
        git(repo, "branch", "feature")
        val found = Git.repo(repo)
        assertEquals(listOf("feature", "main"), found.branches)
        assertEquals("main", found.default)
        assertEquals(repo.toRealPath(), found.mainRoot.toRealPath())
    }

    @Test
    fun `a worktree off a remote base gets a new branch at the base without upstream, and finds the main checkout`() {
        val repo = clone()
        val path = worktreePath(repo, ".claude/worktrees", "ab12cd34")
        Git.addBranchWorktree(repo, path, "worktree-ab12cd34", "origin/feature")
        assertEquals(git(repo, "rev-parse", "origin/feature"), git(path, "rev-parse", "HEAD"))
        assertEquals("worktree-ab12cd34", git(path, "branch", "--show-current"))
        assertEquals("", Git.run(repo, "config", "branch.worktree-ab12cd34.remote", ok = setOf(0, 1)))
        assertEquals(repo.toRealPath(), Git.mainRoot(path).toRealPath())
    }

    @Test
    fun `a worktree at an existing path fails with git's message`() {
        val repo = init("plain")
        val path = repo.resolve("taken").createDirectories()
        path.resolve("file").writeText("x")
        val error = assertThrows<IllegalStateException> { Git.addBranchWorktree(repo, path, "worktree-x", "main") }
        assertContains(error.message!!, "already exists")
    }

    @Test
    fun `included files are the untracked gitignored ones matching worktreeinclude`() {
        val repo = init("plain")
        repo.resolve(".gitignore").writeText(".env\nsecret.txt\ncache/\n")
        repo.resolve(".worktreeinclude").writeText(".env\ntracked.txt\ncache/keep.json\n")
        repo.resolve("tracked.txt").writeText("t")
        git(repo, "add", ".gitignore", "tracked.txt")
        git(repo, "commit", "-m", "files")
        repo.resolve(".env").writeText("KEY=1")
        repo.resolve("secret.txt").writeText("s")
        repo.resolve("cache").createDirectories().resolve("keep.json").writeText("{}")
        repo.resolve("cache/other.json").writeText("{}")
        val files = Git.includedFiles(repo)
        assertEquals(listOf(".env", "cache/keep.json"), files.sorted())

        val worktree = dir.resolve("wt")
        Git.addBranchWorktree(repo, worktree, "worktree-wt", "main")
        copyIncluded(repo, worktree, files)
        assertEquals("KEY=1", worktree.resolve(".env").readText())
        assertEquals("{}", worktree.resolve("cache/keep.json").readText())
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `an input larger than the pipe buffers does not block`() {
        val repo = init("plain")
        repo.resolve(".gitignore").writeText("*.tmp\n")
        val paths = (1..20_000).map { "dir$it/file-with-a-long-name-$it.tmp" }
        val ignored = Git.run(repo, "check-ignore", "-z", "--stdin", input = paths.joinToString("\u0000"))
        assertEquals(paths, ignored.split('\u0000').filter { it.isNotEmpty() })
    }

    @Test
    fun `without worktreeinclude nothing is included`() {
        val repo = init("plain")
        repo.resolve(".gitignore").writeText(".env\n")
        repo.resolve(".env").writeText("KEY=1")
        assertEquals(emptyList(), Git.includedFiles(repo))
    }

    @Test
    fun `a new worktree branch stores its base`() {
        val repo = clone()
        Git.addBranchWorktree(repo, worktreePath(repo, ".claude/worktrees", "ab12cd34"), "worktree-ab12cd34", "origin/feature")
        assertEquals("origin/feature", Git.storedBase(repo, "worktree-ab12cd34"))
    }

    private val idle: (Path) -> Boolean = { false }

    private fun branches(repo: Path) = git(repo, "for-each-ref", "--format=%(refname:short)", "refs/heads").lines()

    @Test
    fun `the main checkout read from files is the one git names, for the checkout and a linked worktree`() {
        val repo = init("main-checkout")
        git(repo, "branch", "topic")
        val path = dir.resolve("wt-main")
        Git.addWorktree(repo, path, "topic", "worktree-x", idle)
        assertEquals(Git.mainRoot(repo), Git.mainCheckout(repo))
        assertEquals(Git.mainRoot(path), Git.mainCheckout(path).toRealPath())
        assertEquals(repo.toRealPath(), Git.mainCheckout(path).toRealPath())
    }

    @Test
    fun `a free local branch is checked out in the new worktree without a new branch`() {
        val repo = init("plain")
        git(repo, "branch", "topic")
        val path = dir.resolve("wt")
        Git.addWorktree(repo, path, "topic", "worktree-x", idle)
        assertEquals("topic", git(path, "branch", "--show-current"))
        assertEquals(listOf("main", "topic"), branches(repo))
    }

    @Test
    fun `a remote branch is checked out as its local namesake, created to track it when missing`() {
        val repo = clone()
        val path = dir.resolve("wt")
        Git.addWorktree(repo, path, "origin/feature", "worktree-x", idle)
        assertEquals("feature", git(path, "branch", "--show-current"))
        assertEquals("origin/feature", git(path, "rev-parse", "--abbrev-ref", "feature@{upstream}"))
        assertEquals(listOf("feature", "main"), branches(repo))
    }

    @Test
    fun `a clean idle worktree holding the branch is taken as it is, the files git ignores in it untouched`() {
        val repo = init("plain")
        repo.resolve(".gitignore").writeText("notes.md\n")
        git(repo, "add", ".gitignore")
        git(repo, "commit", "-m", "ignore notes")
        git(repo, "branch", "topic")
        val held = dir.resolve("held")
        git(repo, "worktree", "add", held.toString(), "topic")
        held.resolve("notes.md").writeText("kept nowhere else")
        val path = dir.resolve("wt")
        assertEquals(held.toRealPath(), Git.addWorktree(repo, path, "topic", "worktree-x", idle).toRealPath())
        assertEquals("kept nowhere else", held.resolve("notes.md").readText())
        assertEquals(false, path.exists())
        assertEquals(listOf("main", "topic"), branches(repo))
    }

    @Test
    fun `a branch whose worktree is gone from disk is checked out anew, and other missing worktrees stay on record`() {
        val repo = init("plain")
        for (name in listOf("topic", "other")) {
            git(repo, "worktree", "add", "-b", name, dir.resolve(name).toString())
            dir.resolve(name).toFile().deleteRecursively()
        }
        val path = dir.resolve("wt")
        assertEquals(path, Git.addWorktree(repo, path, "topic", "worktree-x", idle))
        assertEquals("topic", git(path, "branch", "--show-current"))
        assertEquals(listOf("main", "other", "topic"), Git.listWorktrees(repo).mapNotNull { it.branch }.sorted())
        assertEquals(listOf("main", "topic"), Git.worktrees(repo).mapNotNull { it.branch }.sorted())
    }

    @Test
    fun `forgetting a missing worktree leaves the others on record, also when its parent folder is gone, and refuses one that exists`() {
        val repo = init("plain")
        val here = dir.resolve("here").also { git(repo, "worktree", "add", "--detach", it.toString()) }
        val gone = dir.resolve("parent/gone").also { git(repo, "worktree", "add", "--detach", it.toString()) }
        val unmounted = dir.resolve("unmounted").also { git(repo, "worktree", "add", "--detach", it.toString()) }
        dir.resolve("parent").toFile().deleteRecursively()
        unmounted.toFile().deleteRecursively()
        Git.forgetWorktree(repo, gone)
        assertEquals(listOf("here", "plain", "unmounted"), Git.listWorktrees(repo).map { it.path.fileName.toString() }.sorted())
        assertThrows<IllegalStateException> { Git.forgetWorktree(repo, here) }
        assertEquals(true, here.exists())
    }

    @Test
    fun `a worktree that cannot be taken keeps the branch, and a new branch off it is made`() {
        val repo = init("plain")
        git(repo, "branch", "dirty")
        git(repo, "branch", "busy")
        git(repo, "branch", "locked")
        val dirty = dir.resolve("dirty").also { git(repo, "worktree", "add", it.toString(), "dirty") }
        dirty.resolve("new.txt").writeText("x")
        val busy = dir.resolve("busy").also { git(repo, "worktree", "add", it.toString(), "busy") }
        git(repo, "worktree", "add", "--lock", dir.resolve("locked").toString(), "locked")
        val inBusy: (Path) -> Boolean = { it == busy }
        for ((branch, held) in listOf("dirty" to dirty, "busy" to busy, "locked" to dir.resolve("locked"), "main" to repo)) {
            val path = dir.resolve("wt-$branch")
            assertEquals(path, Git.addWorktree(repo, path, branch, "worktree-$branch", inBusy))
            assertEquals("worktree-$branch", git(path, "branch", "--show-current"))
            assertEquals(branch, Git.storedBase(repo, "worktree-$branch"))
            assertEquals(branch, git(held, "branch", "--show-current"))
        }
    }

    @Test
    fun `removeWorktree removes a clean idle linked worktree`() {
        val repo = init("plain")
        git(repo, "branch", "topic")
        val tree = dir.resolve("wt").also { git(repo, "worktree", "add", it.toString(), "topic") }
        Git.removeWorktree(repo, Git.worktrees(repo).single { it.branch == "topic" }, inUse = idle)
        assertEquals(false, tree.toFile().exists())
        assertEquals(listOf("main", "topic"), branches(repo))
    }

    @Test
    fun `removeWorktree names what only the worktree holds and removes it once exactly that is accepted`() {
        val repo = init("plain")
        repo.resolve(".gitignore").writeText("*.local\n")
        git(repo, "add", ".gitignore")
        git(repo, "commit", "-m", "ignore local files")
        val path = dir.resolve("wt").also { git(repo, "worktree", "add", "--detach", it.toString()) }
        git(path, "commit", "--allow-empty", "-m", "on no branch")
        path.resolve("notes.local").writeText("x")
        path.resolve("new.txt").writeText("x")
        val tree = Git.worktrees(repo).single { it.branch == null }
        val refusal = assertThrows<IllegalStateException> { Git.removeWorktree(repo, tree, inUse = idle) }.message!!
        for (part in listOf("1 uncommitted file (new.txt)", "1 commit on no branch", "1 ignored file", "notes.local")) assertContains(refusal, part)

        val losses = worktreeLosses(repo, tree)
        val forgotOne = assertThrows<IllegalStateException> { Git.removeWorktree(repo, tree, losses.copy(ignored = emptyList()), idle) }.message!!
        assertContains(forgotOne, "notes.local")
        assertEquals(false, "new.txt" in forgotOne)
        assertEquals(true, path.exists())
        Git.removeWorktree(repo, tree, losses, idle)
        assertEquals(false, path.exists())
    }

    @Test
    fun `removeWorktree refuses the main checkout, a locked, a busy and a dirty tree and removes nothing`() {
        val repo = init("plain")
        for (name in listOf("locked", "busy", "dirty", "staged")) git(repo, "branch", name)
        git(repo, "worktree", "add", "--lock", dir.resolve("locked").toString(), "locked")
        val busy = dir.resolve("busy").also { git(repo, "worktree", "add", it.toString(), "busy") }
        val dirty = dir.resolve("dirty").also { git(repo, "worktree", "add", it.toString(), "dirty") }
        dirty.resolve("new.txt").writeText("x")
        val staged = dir.resolve("staged").also { git(repo, "worktree", "add", it.toString(), "staged") }
        staged.resolve("a.txt").writeText("x")
        git(staged, "add", "a.txt")
        val outer = dir.resolve("outer").also { git(repo, "worktree", "add", "-b", "outer", it.toString()) }
        git(repo, "worktree", "add", "-b", "inner", outer.resolve("inner").toString())
        val before = Git.worktrees(repo)
        val refusals = listOf(
            "main" to "main checkout", "locked" to "locked", "busy" to "session is running", "dirty" to "uncommitted", "staged" to "uncommitted", "outer" to "contains",
        )
        for ((branch, reason) in refusals) {
            val error = assertThrows<IllegalStateException> { Git.removeWorktree(repo, before.single { it.branch == branch }) { it == busy } }
            assertContains(error.message!!, reason)
        }
        assertEquals(before, Git.worktrees(repo))
    }

    @Test
    fun `a branch without a stored base has none, and a set one survives a rename`() {
        val repo = init("plain")
        git(repo, "branch", "topic")
        assertEquals(null, Git.storedBase(repo, "topic"))
        Git.setBase(repo, "topic", "main")
        git(repo, "branch", "-m", "topic", "renamed")
        assertEquals("main", Git.storedBase(repo, "renamed"))
    }

    @Test
    fun `the base of a work tree is the stored one, else the default branch`() {
        val repo = clone()
        val path = worktreePath(repo, ".claude/worktrees", "ab12cd34")
        Git.addBranchWorktree(repo, path, "worktree-ab12cd34", "origin/feature")
        assertEquals("origin/feature", Git.baseOf(path))
        git(repo, "checkout", "-b", "topic")
        assertEquals("origin/main", Git.baseOf(repo))
    }

    /** Writes [text] to [name] in [repo] and commits it. */
    private fun commit(repo: Path, name: String, text: String) {
        repo.resolve(name).writeText(text)
        git(repo, "add", name)
        git(repo, "commit", "-m", name)
    }

    private fun state(dir: Path) = checkNotNull(Git.state(dir))

    @Test
    fun `a worktree diffs against the merge base with its stored base, untracked files included`() {
        val repo = clone()
        val path = worktreePath(repo, ".claude/worktrees", "ab12cd34")
        Git.addBranchWorktree(repo, path, "worktree-ab12cd34", "origin/feature")
        commit(path, "a.txt", "1\n2\n")
        path.resolve("a.txt").writeText("1\n2\n3\n")
        path.resolve("new.txt").writeText("x\ny\n")
        val state = state(path)
        assertEquals("worktree-ab12cd34", state.branch)
        assertEquals(false, state.detached)
        assertEquals("origin/feature", state.base)
        assertEquals(true, state.baseStored)
        assertEquals(git(repo, "rev-parse", "origin/feature"), state.mergeBase)
        assertEquals(path.toRealPath(), state.root.toRealPath())
        assertEquals(listOf(FileChange("a.txt", FileChange.Kind.ADDED, 3, 0, UNCOMMITTED), FileChange("new.txt", FileChange.Kind.UNTRACKED, 2, 0, UNCOMMITTED)), state.changes)
        assertEquals(5, state.added)
        assertEquals(0, state.removed)
    }

    @Test
    fun `without a stored base the default branch is the base`() {
        val repo = clone()
        git(repo, "checkout", "-b", "topic")
        commit(repo, "t.txt", "t\n")
        val state = state(repo)
        assertEquals("origin/main", state.base)
        assertEquals(false, state.baseStored)
        assertEquals(listOf(FileChange("t.txt", FileChange.Kind.ADDED, 1, 0, COMMITTED)), state.changes)
    }

    @Test
    fun `commits the base got after the branch was cut are not changes`() {
        val repo = clone()
        git(repo, "checkout", "-b", "topic")
        commit(repo, "t.txt", "t\n")
        commit(dir.resolve("upstream"), "u.txt", "u\n")
        git(repo, "fetch")
        assertEquals(listOf(FileChange("t.txt", FileChange.Kind.ADDED, 1, 0, COMMITTED)), state(repo).changes)
    }

    @Test
    fun `a change is uncommitted, committed but not pushed to the upstream, or pushed`() {
        val repo = clone()
        git(repo, "checkout", "-q", "-b", "topic")
        commit(repo, "pushed.txt", "p\n")
        commit(repo, "edited.txt", "e\n")
        git(repo, "push", "-q", "-u", "origin", "topic")
        commit(repo, "local.txt", "l\n")
        repo.resolve("edited.txt").writeText("e\nf\n")
        repo.resolve("new.txt").writeText("n\n")
        assertEquals(
            listOf(
                FileChange("edited.txt", FileChange.Kind.ADDED, 2, 0, UNCOMMITTED), FileChange("local.txt", FileChange.Kind.ADDED, 1, 0, COMMITTED),
                FileChange("pushed.txt", FileChange.Kind.ADDED, 1, 0, PUSHED), FileChange("new.txt", FileChange.Kind.UNTRACKED, 1, 0, UNCOMMITTED),
            ),
            state(repo).changes,
        )
    }

    @Test
    fun `the commits of a branch since its merge base are listed newest first, those its upstream lacks unpushed`() {
        val repo = clone()
        git(repo, "checkout", "-q", "-b", "topic")
        commit(repo, "pushed.txt", "p\n")
        git(repo, "push", "-q", "-u", "origin", "topic")
        commit(repo, "local.txt", "l\n")
        // A commit the base gets after the fork is no commit of the branch.
        commit(dir.resolve("upstream"), "u.txt", "u\n")
        git(repo, "fetch", "-q")
        val state = state(repo)
        assertEquals(
            listOf(Commit(git(repo, "rev-parse", "HEAD"), "local.txt", false), Commit(git(repo, "rev-parse", "HEAD^"), "pushed.txt", true)),
            Git.commits(repo, checkNotNull(state.mergeBase), "topic"),
        )
        // Without an upstream, and detached, nothing is pushed.
        assertEquals(listOf(false, false), Git.commits(repo, checkNotNull(state.mergeBase), null).map { it.pushed })
    }

    @Test
    fun `a commit's changes are the files it changed against its parent`() {
        val repo = init("plain")
        commit(repo, "kept.txt", "a\nb\n")
        commit(repo, "gone.txt", "g\n")
        repo.resolve("kept.txt").writeText("a\nc\nd\n")
        repo.resolve("new.txt").writeText("n\n")
        git(repo, "rm", "-q", "gone.txt")
        git(repo, "add", ".")
        git(repo, "commit", "-q", "-m", "edit")
        // Uncommitted edits are not the commit's.
        repo.resolve("new.txt").writeText("changed\n")
        assertEquals(
            listOf(
                FileChange("gone.txt", FileChange.Kind.DELETED, 0, 1, PUSHED), FileChange("kept.txt", FileChange.Kind.MODIFIED, 2, 1, PUSHED),
                FileChange("new.txt", FileChange.Kind.ADDED, 1, 0, PUSHED),
            ),
            Git.commitChanges(repo, git(repo, "rev-parse", "HEAD"), PUSHED),
        )
    }

    @Test
    fun `commits the upstream got meanwhile do not make pushed changes unpushed`() {
        val repo = clone()
        git(repo, "checkout", "-q", "-b", "topic")
        commit(repo, "a.txt", "a\n")
        git(repo, "push", "-q", "-u", "origin", "topic")
        // The upstream's topic changes the same file: a plain diff against it would name a.txt.
        val upstream = dir.resolve("upstream")
        git(upstream, "checkout", "-q", "topic")
        commit(upstream, "a.txt", "a\nb\n")
        git(repo, "fetch", "-q")
        assertEquals(listOf(FileChange("a.txt", FileChange.Kind.ADDED, 1, 0, PUSHED)), state(repo).changes)
    }

    @Test
    fun `a stored base that names no commit leaves changes null`() {
        val repo = init("plain")
        git(repo, "checkout", "-b", "topic")
        Git.setBase(repo, "topic", "gone")
        val state = state(repo)
        assertEquals("gone", state.base)
        assertEquals(true, state.baseStored)
        assertEquals(null, state.mergeBase)
        assertEquals(null, state.changes)
        assertEquals("Base gone no longer exists", state.problem)
    }

    @Test
    fun `a base without history in common with HEAD is a problem, not a failure`() {
        val repo = init("plain")
        git(repo, "checkout", "-q", "--orphan", "pages")
        commit(repo, "p.txt", "p\n")
        git(repo, "checkout", "-q", "main")
        Git.setBase(repo, "main", "pages")
        val state = state(repo)
        assertEquals("main", state.branch)
        assertEquals(null, state.changes)
        assertEquals("Base pages shares no history with main", state.problem)
    }

    @Test
    fun `a default branch that cannot be told keeps the branch and names the problem`() {
        val repo = dir.resolve("develop").createDirectories().also { git(it, "init", "-b", "develop") }
        commit(repo, "a.txt", "a\n")
        val state = state(repo)
        assertEquals("develop", state.branch)
        assertEquals(null, state.base)
        assertEquals(null, state.changes)
        assertContains(state.problem!!, "cannot tell the default branch")
    }

    @Test
    fun `an untracked nested repository is not a changed file`() {
        val repo = init("outer")
        init("outer/inner")
        repo.resolve("new.txt").writeText("n\n")
        assertEquals(listOf(FileChange("new.txt", FileChange.Kind.UNTRACKED, 1, 0, UNCOMMITTED)), state(repo).changes)
    }

    @Test
    fun `uncommitted edits and deletions count against the merge base`() {
        val repo = init("changed")
        commit(repo, "a.txt", "1\n2\n3\n")
        commit(repo, "b.txt", "1\n2\n")
        repo.resolve("a.txt").writeText("1\nX\n3\n4\n5\n")
        git(repo, "rm", "-q", "b.txt")
        val state = state(repo)
        assertEquals("main", state.branch)
        assertEquals("main", state.base)
        assertEquals(git(repo, "rev-parse", "HEAD"), state.mergeBase)
        assertEquals(listOf(FileChange("a.txt", FileChange.Kind.MODIFIED, 3, 1, UNCOMMITTED), FileChange("b.txt", FileChange.Kind.DELETED, 0, 2, UNCOMMITTED)), state.changes)
    }

    @Test
    fun `uncommitted changes count against HEAD, not the merge base`() {
        val repo = init("sinceHead")
        git(repo, "checkout", "-q", "-b", "feature")
        commit(repo, "a.txt", "1\n2\n")
        commit(repo, "b.txt", "1\n")
        repo.resolve("a.txt").writeText("1\n2\n3\n")
        repo.resolve("c.txt").writeText("c\n")
        val state = state(repo)
        // Against the merge base a.txt is new, with all its lines; against HEAD it gained one; b.txt is only committed.
        assertEquals(FileChange("a.txt", FileChange.Kind.ADDED, 3, 0, UNCOMMITTED), state.changes!!.first { it.path == "a.txt" })
        assertEquals(
            listOf(FileChange("a.txt", FileChange.Kind.MODIFIED, 1, 0, UNCOMMITTED), FileChange("c.txt", FileChange.Kind.UNTRACKED, 1, 0, UNCOMMITTED)),
            state.uncommitted,
        )
    }

    @Test
    fun `a detached head diffs against the default branch`() {
        val repo = init("detached")
        git(repo, "checkout", "--detach")
        val state = state(repo)
        assertEquals("detached at ${git(repo, "rev-parse", "--short=7", "HEAD")}", state.branch)
        assertEquals(true, state.detached)
        assertEquals("main", state.base)
        assertEquals(false, state.baseStored)
        assertEquals(emptyList(), state.changes)
    }

    @Test
    fun `a repository without commits lists its files as untracked`() {
        val repo = dir.resolve("unborn").createDirectories().also { git(it, "init", "-b", "main") }
        repo.resolve("a.txt").writeText("a\n")
        val state = state(repo)
        assertEquals("main", state.branch)
        assertEquals(null, state.base)
        assertEquals(null, state.mergeBase)
        assertEquals(listOf(FileChange("a.txt", FileChange.Kind.UNTRACKED, 1, 0, UNCOMMITTED)), state.changes)
    }

    @Test
    fun `from a subdirectory paths are relative to the root and untracked files outside it count`() {
        val repo = init("nested")
        commit(repo, "a.txt", "a\n")
        val sub = repo.resolve("sub").createDirectories()
        repo.resolve("a.txt").writeText("b\n")
        sub.resolve("s.txt").writeText("s\n")
        repo.resolve("top.txt").writeText("t\n")
        val state = state(sub)
        assertEquals(repo.toRealPath(), state.root.toRealPath())
        assertEquals(
            listOf(FileChange("a.txt", FileChange.Kind.MODIFIED, 1, 1, UNCOMMITTED), FileChange("sub/s.txt", FileChange.Kind.UNTRACKED, 1, 0, UNCOMMITTED), FileChange("top.txt", FileChange.Kind.UNTRACKED, 1, 0, UNCOMMITTED)),
            state.changes,
        )
    }

    @Test
    fun `lines are counted as git counts them and a binary file has none`() {
        assertEquals(0, lineCount(byteArrayOf()))
        assertEquals(1, lineCount("a".toByteArray()))
        assertEquals(1, lineCount("a\n".toByteArray()))
        assertEquals(2, lineCount("a\nb".toByteArray()))
        assertEquals(0, lineCount(byteArrayOf(97, 0, 10)))
    }

    @Test
    fun `show reads a file as it was in a commit`() {
        val repo = init("shown")
        commit(repo, "a.txt", "old\n")
        repo.resolve("a.txt").writeText("new\n")
        assertEquals("old\n", Git.show(repo, git(repo, "rev-parse", "HEAD"), "a.txt").toString(Charsets.UTF_8))
    }

    @Test
    fun `rangeSize counts the commits and files of a range, names with a space or non-ASCII letters once each`() {
        val repo = init("repo")
        val start = git(repo, "rev-parse", "HEAD")
        repo.resolve("a b.txt").writeText("1\n")
        git(repo, "add", ".")
        git(repo, "commit", "-m", "one")
        repo.resolve("zażółć.txt").writeText("2\n")
        repo.resolve("a b.txt").writeText("3\n")
        git(repo, "add", ".")
        git(repo, "commit", "-m", "two")
        val head = git(repo, "rev-parse", "HEAD")
        assertEquals(RangeSize(2, 2), Git.rangeSize(repo, "$start..$head"))
        assertEquals(RangeSize(0, 0), Git.rangeSize(repo, "$head..$head"))
    }

    @Test
    fun `the nearest bases of a branch put first the one it forked from last, even after that one moved on`() {
        val repo = init("repo")
        git(repo, "branch", "old")
        git(repo, "commit", "--allow-empty", "-m", "second")
        git(repo, "checkout", "-b", "feature")
        git(repo, "commit", "--allow-empty", "-m", "third")
        git(repo, "checkout", "main")
        git(repo, "commit", "--allow-empty", "-m", "after the fork")
        git(repo, "checkout", "-b", "side", "old")
        git(repo, "commit", "--allow-empty", "-m", "side")
        git(repo, "checkout", "feature")
        assertEquals(listOf("main", "old", "side"), Git.nearestBases(repo, "feature", keepContaining = true))
        git(repo, "checkout", "-b", "stacked")
        git(repo, "commit", "--allow-empty", "-m", "on top of feature")
        git(repo, "checkout", "feature")
        assertEquals(listOf("main", "old", "side"), Git.nearestBases(repo, "feature", keepContaining = false))
    }

    @Test
    fun `branchOf names the checked-out branch and is null outside a repository`() {
        assertEquals("main", Git.branchOf(init("repo")))
        assertEquals(null, Git.branchOf(dir.resolve("plain").createDirectories()))
    }

    @Test
    fun `head reads the work tree and branch of a checkout, a subfolder and a linked worktree, and no branch when detached`() {
        val repo = init("repo")
        git(repo, "checkout", "-b", "feature/x")
        assertEquals(Git.Head(repo, "feature/x"), Git.head(repo))
        assertEquals(Git.Head(repo, "feature/x"), Git.head(repo.resolve("sub").createDirectories()))
        val worktree = dir.resolve("wt")
        git(repo, "worktree", "add", "-b", "wt-branch", worktree.toString())
        assertEquals(Git.Head(worktree, "wt-branch"), Git.head(worktree.resolve("sub").createDirectories()))
        git(worktree, "checkout", "--detach")
        assertEquals(Git.Head(worktree, null), Git.head(worktree))
        assertEquals(null, Git.head(dir.resolve("plain").createDirectories()))
        // A removed worktree is no part of the repository its folder lay in.
        git(repo, "worktree", "remove", "--force", worktree.toString())
        assertEquals(null, Git.head(worktree))
        assertEquals(null, Git.head(repo.resolve("gone")))
        // Its folder outlives its git dir when an open file stops `git worktree remove`, or the main checkout moves.
        worktree.createDirectories().resolve(".git").writeText("gitdir: ${repo.resolve(".git/worktrees/gone").toString().replace('\\', '/')}\n")
        assertEquals(null, Git.head(worktree))
        // A repository without commits has its branch already.
        assertEquals("main", Git.headBranch(dir.resolve("unborn").createDirectories().also { git(it, "init", "-b", "main") }))
    }

    @Test
    fun `state outside a repository is null`() {
        assertEquals(null, Git.state(dir.resolve("plain").createDirectories()))
    }

    @Test
    fun `state of a broken repository fails with git's message`() {
        val broken = dir.resolve("broken").createDirectories().also { it.resolve(".git").writeText("gitdir: nowhere\n") }
        assertContains(assertThrows<IllegalStateException> { Git.state(broken) }.message!!, "not a git repository")
    }

    @Test
    fun `worktrees git adds are dated in the order git made them, each with the branch checked out there`() {
        val repo = init("repo")
        git(repo, "worktree", "add", "-b", "older", dir.resolve("a").toString())
        git(repo, "worktree", "add", "--detach", dir.resolve("b").toString())
        val listed = gitWorktrees(repo).sortedByDescending { it.created }
        assertEquals(listOf(dir.resolve("b"), dir.resolve("a")), listed.map { it.path.toRealPath() })
        assertEquals(listOf(null, "older"), listed.map { Git.headBranch(it.path) })
    }

    @Test
    fun `a worktree git records by a relative path is found where it lies`() {
        val repo = init("repo")
        git(repo, "worktree", "add", "--relative-paths", "-b", "rel", dir.resolve("rel").toString())
        assertEquals(listOf(dir.resolve("rel").toRealPath()), gitWorktrees(repo).map { it.path.toRealPath() })
    }

    @Test
    fun `a branch merged by a pull request merge is merged with its number, and a commit after the merge is new work`() {
        val repo = init("fate")
        git(repo, "switch", "-c", "feature")
        repo.resolve("a.txt").writeText("a")
        git(repo, "add", "a.txt")
        git(repo, "commit", "-m", "a")
        git(repo, "switch", "main")
        git(repo, "merge", "--no-ff", "-m", "Merged in feature (pull request #12)", "feature")
        val merge = git(repo, "rev-parse", "HEAD")
        assertEquals(BranchFate(0, BranchFate.Merged(merge, 12)), Git.branchFate(repo, "feature"))
        assertEquals(null, Git.branchFate(repo, "main"))
        assertEquals(null, Git.branchFate(repo, "nope"))
        git(repo, "switch", "feature")
        repo.resolve("b.txt").writeText("b")
        assertEquals(setOf(repo.resolve("b.txt").normalize()), Git.uncommitted(repo))
        git(repo, "add", "b.txt")
        git(repo, "commit", "-m", "b")
        assertEquals(BranchFate(1, null), Git.branchFate(repo, "feature"))
    }

    @Test
    fun `a branch merged into a non-default remote branch and deleted on remote reports zero unpushed and its merge`() {
        val origin = init("origin-remote")
        git(origin, "switch", "-c", "release/public")
        origin.resolve("rel.txt").writeText("rel")
        git(origin, "add", "rel.txt")
        git(origin, "commit", "-m", "release base")
        git(origin, "switch", "main")

        val clone = dir.resolve("clone-remote")
        git(dir, "clone", origin.toString(), clone.toString())

        // Branch off origin/release/public, commit, push, merge into release/public on remote, then delete remote branch and prune.
        git(clone, "switch", "-c", "feat/on-release", "origin/release/public")
        clone.resolve("feat.txt").writeText("feat")
        git(clone, "add", "feat.txt")
        git(clone, "commit", "-m", "feat work")
        git(clone, "push", "-u", "origin", "feat/on-release")

        git(origin, "switch", "release/public")
        git(origin, "merge", "--no-ff", "-m", "Merged in feat/on-release (pull request #77)", "feat/on-release")
        val mergeSha = git(origin, "rev-parse", "HEAD")
        git(origin, "branch", "-D", "feat/on-release")
        git(origin, "switch", "main")

        git(clone, "fetch", "--prune", "origin")
        assertEquals(BranchFate(0, BranchFate.Merged(mergeSha, 77)), Git.branchFate(clone, "feat/on-release"))

        // Also test fast-forward merge into non-default remote branch with remote branch deleted -> 0 unpushed.
        git(clone, "switch", "-c", "feat/ff-release", "origin/release/public")
        clone.resolve("ff.txt").writeText("ff")
        git(clone, "add", "ff.txt")
        git(clone, "commit", "-m", "ff work")
        git(clone, "push", "-u", "origin", "feat/ff-release")

        git(origin, "switch", "release/public")
        git(origin, "merge", "--ff-only", "feat/ff-release")
        git(origin, "branch", "-D", "feat/ff-release")
        git(origin, "switch", "main")

        git(clone, "fetch", "--prune", "origin")
        assertEquals(BranchFate(0, null), Git.branchFate(clone, "feat/ff-release"))
    }

    @Test
    fun `changedLines gives old-side ranges since a commit, uncommitted edits included`() {
        val repo = init("ranges")
        repo.resolve("a.txt").writeText((1..10).joinToString("\n", postfix = "\n"))
        repo.resolve("b.txt").writeText("-- one\ntwo\n")
        git(repo, "add", ".")
        git(repo, "commit", "-m", "base")
        val base = git(repo, "rev-parse", "HEAD")
        repo.resolve("a.txt").writeText((1..10).filter { it != 3 && it != 4 }.joinToString("\n", postfix = "\n").replace("7\n", "7\nnew\n").replace("9\n", "nine\n"))
        git(repo, "commit", "-am", "edit")
        repo.resolve("b.txt").writeText("two\n")
        repo.resolve("c.txt").writeText("x\n")
        git(repo, "add", "c.txt")
        assertEquals(mapOf("a.txt" to listOf(3..4, 7..7, 9..9), "b.txt" to listOf(1..1), "c.txt" to listOf(0..0)), Git.changedLines(repo, base))
        assertEquals(1, Git.commitsBetween(repo, base))
    }

    @Test
    fun `changedLines and commitsBetween are null for a commit that is gone`() {
        val repo = init("gone")
        assertEquals(null, Git.changedLines(repo, "0".repeat(40)))
        assertEquals(null, Git.commitsBetween(repo, "0".repeat(40)))
    }

    @Test
    fun `commitsBetween and changedLines are null for a commit a rebase took out of the history`() {
        val repo = init("rebased")
        repo.resolve("a.txt").writeText("1\n")
        git(repo, "add", ".")
        git(repo, "commit", "-m", "old")
        val old = git(repo, "rev-parse", "HEAD")
        git(repo, "commit", "--amend", "-m", "rewritten")
        assertEquals(null, Git.commitsBetween(repo, old), "the old commit is still in the reflog, but not an ancestor of HEAD")
        assertEquals(null, Git.changedLines(repo, old))
        assertEquals(emptyMap(), Git.changedLines(repo, "HEAD"))
        assertEquals(0, Git.commitsBetween(repo, "HEAD"))
    }

    @Test
    fun `changedLines keys are exact paths for names with a space or non-ASCII letters`() {
        val repo = init("names")
        val names = listOf("a b.txt", "zażółć.txt")
        names.forEach { repo.resolve(it).writeText("1\n2\n3\n") }
        git(repo, "add", ".")
        git(repo, "commit", "-m", "base")
        val base = git(repo, "rev-parse", "HEAD")
        names.forEach { repo.resolve(it).writeText("1\nx\n3\n") }
        assertEquals(names.associateWith { listOf(2..2) }, Git.changedLines(repo, base))
    }

    @Test
    fun `headerPath strips the TAB git adds after a name with a space and maps dev null to null`() {
        assertEquals("a b.txt", Git.headerPath("--- a b.txt\t"))
        assertEquals("a.txt", Git.headerPath("+++ a.txt"))
        assertEquals(null, Git.headerPath("--- /dev/null"))
    }

    @Test
    fun `headerPath throws on a quoted name, naming the whole header line`() {
        val e = assertThrows<IllegalStateException> { Git.headerPath("+++ \"a\tb.txt\"") }
        assertContains(e.message.orEmpty(), "+++ \"a\tb.txt\"")
    }

    @Test
    fun `remoteUrl, isValidBranchName, fetchBranch and fastForwardIfUnused work against a clone`() {
        val upstream = init("upstream-ff")
        git(upstream, "checkout", "-b", "feature")
        git(upstream, "commit", "--allow-empty", "-m", "v1")
        git(upstream, "checkout", "main")
        git(dir, "clone", upstream.toString(), "clone-ff")
        val clone = dir.resolve("clone-ff")
        git(clone, "branch", "feature", "origin/feature")

        assertEquals(upstream.toString(), Git.remoteUrl(clone))
        assertEquals(null, Git.remoteUrl(clone, "missing"))
        assertEquals(true, Git.isValidBranchName(clone, "feature/Shop-123"))
        assertEquals(false, Git.isValidBranchName(clone, "--upload-pack=x"))
        assertEquals(false, Git.isValidBranchName(clone, "bad..name"))

        git(upstream, "checkout", "feature")
        git(upstream, "commit", "--allow-empty", "-m", "v2")
        val latest = git(upstream, "rev-parse", "HEAD")

        Git.fetchBranch(clone, "feature")
        assertEquals(latest, git(clone, "rev-parse", "origin/feature"))
        assertEquals(true, Git.fastForwardIfUnused(clone, "feature", "origin/feature"))
        assertEquals(latest, git(clone, "rev-parse", "feature"))
        assertEquals(false, Git.fastForwardIfUnused(clone, "feature", "origin/feature"))
    }

    @Test
    fun `fetchRemote and pullFastForward handle updated, up-to-date, dirty, no-upstream, and diverged worktrees`() {
        val upstream = init("upstream-pull")
        git(dir, "clone", upstream.toString(), "clone-pull")
        val clone = dir.resolve("clone-pull")

        // Already up to date
        assertEquals(true, Git.fetchRemote(clone))
        assertEquals(PullOutcome.UP_TO_DATE, Git.pullFastForward(clone).outcome)

        // Upstream advances -> clean fast-forward updates HEAD
        git(upstream, "commit", "--allow-empty", "-m", "upstream-1")
        val latest = git(upstream, "rev-parse", "HEAD")
        val updated = Git.pullFastForward(clone)
        assertEquals(PullOutcome.UPDATED, updated.outcome)
        assertEquals(latest, git(clone, "rev-parse", "HEAD"))

        // Dirty worktree -> skipped without modifying files
        clone.resolve("dirty.txt").writeText("wip")
        assertEquals(PullOutcome.SKIPPED_DIRTY, Git.pullFastForward(clone).outcome)
        clone.resolve("dirty.txt").toFile().delete()

        // Branch without upstream -> skipped
        git(clone, "checkout", "-b", "local-only")
        assertEquals(PullOutcome.SKIPPED_NO_UPSTREAM, Git.pullFastForward(clone).outcome)
        git(clone, "checkout", "main")

        // Diverged branch -> failed without merge commit
        git(upstream, "commit", "--allow-empty", "-m", "upstream-2")
        git(clone, "commit", "--allow-empty", "-m", "local-diverged")
        assertEquals(PullOutcome.FAILED_DIVERGED, Git.pullFastForward(clone).outcome)

        // Repo without origin -> fetchRemote returns false
        val plain = init("plain-no-origin")
        assertEquals(false, Git.fetchRemote(plain))
    }

    @Test
    fun `git runs with terminal and credential prompts disabled`() {
        val repo = init("env")
        val env = Git.run(repo, "-c", "alias.env=!printf '%s|%s' \"\$GIT_TERMINAL_PROMPT\" \"\$GCM_INTERACTIVE\"", "env")
        assertEquals("0|never", env)
    }

    @Test
    @Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a hanging git command times out and throws GitFailure`() {
        val repo = init("timeout")
        val e = assertThrows<GitFailure> {
            Git.run(repo, "-c", "alias.hang=!sleep 10", "hang", timeout = Duration.ofMillis(300))
        }
        assertContains(e.message.orEmpty(), "timed out")
    }

    @Test
    fun `a failing git command with large stdin still throws GitFailure with stderr`() {
        val repo = init("early-fail")
        val largeInput = "x\n".repeat(100_000)
        val e = assertThrows<GitFailure> {
            Git.run(repo, "not-a-real-subcommand", input = largeInput)
        }
        assertContains(e.message.orEmpty(), "not-a-real-subcommand")
    }

    @Test
    @Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `interrupting a running git command kills the process and preserves the interrupt flag`() {
        val repo = init("interrupt")
        var caughtInterrupt = false
        var flagPreserved = false
        val worker = Thread {
            try {
                Git.run(repo, "-c", "alias.hang=!sleep 10", "hang", timeout = Duration.ofSeconds(30))
            } catch (_: InterruptedException) {
                caughtInterrupt = true
                flagPreserved = Thread.currentThread().isInterrupted
            }
        }
        worker.start()
        Thread.sleep(250)
        worker.interrupt()
        worker.join(5_000)
        assertEquals(false, worker.isAlive, "git worker did not stop on interrupt")
        assertEquals(true, caughtInterrupt)
        assertEquals(true, flagPreserved)
    }
}
