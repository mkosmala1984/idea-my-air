package dev.myair.actions

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Runs the real `git` on PATH against repositories in a temp directory. */
class WorktreeLossesTest {
    @TempDir
    lateinit var dir: Path

    private lateinit var repo: Path

    private fun git(at: Path, vararg args: String) =
        Git.run(at, "-c", "user.name=t", "-c", "user.email=t@t", "-c", "protocol.file.allow=always", *args).trim()

    @BeforeEach
    fun init() {
        repo = dir.resolve("repo").createDirectories()
        git(repo, "init", "-b", "main")
        repo.resolve(".gitignore").writeText(".env\nnotes/\nbuild/\nnode_modules/\n*.log\n.idea/\n")
        git(repo, "add", ".gitignore")
        git(repo, "commit", "-m", "first")
    }

    private fun worktree(name: String, branch: String? = name): Path = dir.resolve(name).also {
        if (branch == null) git(repo, "worktree", "add", "--detach", it.toString()) else git(repo, "worktree", "add", "-b", branch, it.toString())
    }

    private fun Path.write(file: String, text: String = "x") = resolve(file).also { it.parent.createDirectories() }.writeText(text)

    private fun losses(path: Path) =
        worktreeLosses(repo, Git.listWorktrees(repo).single { it.path.fileName == path.fileName })

    @Test
    fun `a fresh worktree holds nothing of its own, and changed, staged and untracked files are uncommitted`() {
        val tree = worktree("wt")
        assertTrue(losses(tree).isEmpty)
        tree.write(".gitignore", "changed")
        tree.write("staged.txt")
        git(tree, "add", "staged.txt")
        tree.write("with space/new é.txt")
        assertEquals(WorktreeLosses(uncommitted = listOf(".gitignore", "staged.txt", "with space/new é.txt")), losses(tree).let { it.copy(uncommitted = it.uncommitted.sorted()) })
    }

    @Test
    fun `an ignored file counts when the main checkout lacks it or has other content, not when both have the same`() {
        val tree = worktree("wt")
        repo.write(".env", "KEY=1")
        tree.write(".env", "KEY=1")
        repo.write("notes/same.md", "a")
        tree.write("notes/same.md", "a")
        assertTrue(losses(tree).isEmpty)

        tree.write(".env", "KEY=2")
        repo.write("notes/edited.md", "before")
        tree.write("notes/edited.md", "after!")
        tree.write("notes/deep/new.md")
        assertEquals(listOf(".env", "notes/deep/new.md", "notes/edited.md"), losses(tree).ignored.sorted())
        assertEquals(emptyList(), losses(tree).uncommitted)
    }

    @Test
    fun `build output, logs and the IDE's own files do not count, changes shelved in the IDE do`() {
        val tree = worktree("wt")
        for (file in listOf("build/libs/app.jar", "node_modules/x/index.js", "server.log", ".idea/workspace.xml")) tree.write(file)
        assertTrue(losses(tree).isEmpty)
        tree.write(".idea/shelf/fix.patch")
        assertEquals(listOf(".idea/shelf/fix.patch"), losses(tree).ignored)
    }

    @Test
    fun `commits of a detached HEAD are stranded until a branch or tag holds them, those of a branch never are`() {
        val onBranch = worktree("topic")
        git(onBranch, "commit", "--allow-empty", "-m", "on the branch")
        assertEquals(0, losses(onBranch).stranded)

        val detached = worktree("detached", branch = null)
        assertEquals(0, losses(detached).stranded)
        repeat(2) { git(detached, "commit", "--allow-empty", "-m", "commit $it") }
        assertEquals(WorktreeLosses(stranded = 2), losses(detached))
        git(detached, "tag", "kept")
        assertEquals(0, losses(detached).stranded)
    }

    @Test
    fun `of a worktree whose directory is gone only its stranded commits are left`() {
        val detached = worktree("detached", branch = null)
        git(detached, "commit", "--allow-empty", "-m", "on no branch")
        detached.write("notes/new.md")
        detached.toFile().deleteRecursively()
        assertEquals(WorktreeLosses(stranded = 1), losses(detached))
    }

    @Test
    fun `a repository inside an ignored folder is one loss, whatever it holds`() {
        val tree = worktree("wt")
        val nested = tree.resolve("notes/nested").createDirectories()
        git(nested, "init", "-b", "main")
        nested.write("a.txt")
        nested.write("b.txt")
        assertEquals(listOf("notes/nested/"), losses(tree).ignored)
    }

    @Test
    fun `an ignored folder with more files of its own than can be named is one loss`() {
        val tree = worktree("wt")
        repeat(201) { tree.write("notes/n$it.md") }
        assertEquals(listOf("notes/"), losses(tree).ignored)
    }

    @Test
    fun `what a junction or link in an ignored folder points at is not the worktree's`() {
        val tree = worktree("wt")
        val elsewhere = dir.resolve("elsewhere").createDirectories()
        elsewhere.write("file.md")
        tree.resolve("notes").createDirectories()
        val link = tree.resolve("notes/link")
        ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), elsewhere.toString()).redirectErrorStream(true).start()
            .also { it.inputStream.readBytes() }.waitFor()
        assertTrue(Files.exists(link.resolve("file.md")))
        assertTrue(losses(tree).isEmpty)
    }

    @Test
    fun `a submodule checked out in the worktree is named, as its commits lie in the worktree's git dir`() {
        val library = dir.resolve("library").createDirectories()
        git(library, "init", "-b", "main")
        git(library, "commit", "--allow-empty", "-m", "first")
        git(repo, "submodule", "add", library.toString(), "lib")
        git(repo, "commit", "-m", "add the library")
        val tree = worktree("wt")
        assertTrue(losses(tree).isEmpty)
        git(tree, "submodule", "update", "--init")
        assertEquals(WorktreeLosses(submodules = listOf("lib")), losses(tree))
    }

    @Test
    fun `losses beyond the accepted ones are what is left, whatever else was accepted`() {
        val losses = WorktreeLosses(listOf("a", "b"), 3, listOf(".env"), listOf("lib"))
        assertTrue((losses - losses).isEmpty)
        assertEquals(WorktreeLosses(listOf("b"), 1, listOf(".env")), losses - WorktreeLosses(listOf("a", "gone"), 2, submodules = listOf("lib")))
        assertTrue((WorktreeLosses() - losses).isEmpty)
    }

    @Test
    fun `losses are described by kind, count and the first files`() {
        assertEquals(emptyList(), WorktreeLosses().describe())
        assertEquals(
            listOf(
                "3 uncommitted files (a, b and 1 more)",
                "1 commit on no branch",
                "2 ignored files missing or different in the main checkout (.env, notes/)",
                "1 submodule with its own history (lib)",
            ),
            WorktreeLosses(listOf("a", "b", "c"), 1, listOf(".env", "notes/"), listOf("lib")).describe(names = 2),
        )
    }

    @Test
    fun `what tools make again is told from what a user would miss`() {
        for (path in listOf(
            "build/", "app/target/", "web/node_modules/react/index.js", ".gradle/", ".idea/workspace.xml", ".idea/libraries/", "module/app.iml",
            "logs/", "server.log", "__pycache__/", ".claude/settings.local.json", "app/.surefire-04D102F6D4F3825470734EEBCE31F6195E45930D", ".stryker-tmp/", "Thumbs.db",
        )) assertTrue(isRegenerated(path), path)
        for (path in listOf(
            ".env", "config/.env.local", "notes.md", "docs/superpowers/", "docs/superpowers/plans/plan.md", ".claude/decisions/a.md", ".claude/", ".idea/", ".idea/shelf/", ".idea/shelf/fix.patch",
            "e2e/storageState/admin.json", ".run/App.run.xml", "builder/", "my.logbook",
        )) assertFalse(isRegenerated(path), path)
    }
}
