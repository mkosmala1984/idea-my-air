package dev.myair.actions

import dev.myair.store.Preset
import dev.myair.store.Variant
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VariantFanOutTest {
    @TempDir
    lateinit var dir: Path

    private val date = LocalDate.of(2026, 12, 10)
    private val variants = listOf(Variant("opus", "high"), Variant("sonnet", "medium"), Variant(effort = "low"))
    private val preset = Preset("Compare", variants = variants, worktree = true, base = "main")

    private fun git(repo: Path, vararg args: String): String =
        Git.run(repo, "-c", "user.name=t", "-c", "user.email=t@t", *args).trim()

    private fun initRepo(name: String): Path = dir.resolve(name).createDirectories().also {
        git(it, "init", "-b", "main")
        it.resolve("a.txt").writeText("v1\n")
        git(it, "add", "a.txt")
        git(it, "commit", "-m", "init")
    }

    @Test
    fun `variantSlug, variantShortLabel, and fanOutBranchName format cleanly`() {
        assertEquals("opus-high", variantSlug(Variant("opus", "high")))
        assertEquals("sonnet", variantSlug(Variant("sonnet")))
        assertEquals("low", variantSlug(Variant(effort = "low")))

        assertEquals("Opus · High", variantShortLabel(Variant("opus", "high")))
        assertEquals("Low", variantShortLabel(Variant(effort = "low")))

        assertEquals(
            "origin-main-2026-12-10-3fb8-opus-high",
            fanOutBranchName("origin/main", date, "3fb81234", null, Variant("opus", "high")),
        )
        assertEquals(
            "ABC-1234-auth-sonnet-medium",
            fanOutBranchName("origin/main", date, "3fb81234", "ABC-1234-auth", Variant("sonnet", "medium")),
        )
    }

    @Test
    fun `fanOutGroupFolderName sanitizes slashes and avoids sibling collisions`() {
        assertEquals("Variants: fix-auth", fanOutGroupFolderName("fix/auth", emptySet()))
        assertEquals("Variants: fix-auth (2)", fanOutGroupFolderName("fix/auth", setOf("variants: fix-auth")))
        assertEquals("Variants: fix-auth (3)", fanOutGroupFolderName("fix/auth", setOf("Variants: fix-auth", "Variants: fix-auth (2)")))
    }

    @Test
    fun `planVariantFanOut refuses fewer than 2 variants, branch collisions, and path collisions`() {
        val repo = dir.resolve("repo")
        assertThrows<IllegalArgumentException> {
            planVariantFanOut(preset, listOf(Variant("opus", "high")), repo, ".claude/worktrees", "main", "sha", "go", null, listOf("main"), date, "abcd")
        }
        assertThrows<IllegalArgumentException> {
            planVariantFanOut(
                preset, variants, repo, ".claude/worktrees", "main", "sha", "go", "ABC-1",
                existingBranches = listOf("main", "ABC-1-opus-high"), date = date, runId = "abcd",
                pathExists = { false },
            )
        }
        val collidingPath = worktreePath(repo, ".claude/worktrees", "ABC-1-sonnet-medium")
        assertThrows<IllegalArgumentException> {
            planVariantFanOut(
                preset, variants, repo, ".claude/worktrees", "main", "sha", "go", "ABC-1",
                existingBranches = listOf("main"), date = date, runId = "abcd",
                pathExists = { it == collidingPath },
            )
        }
    }

    @Test
    fun `createFanOutWorktrees branches all variants from the exact same baseCommit and copies worktreeinclude`() {
        val repo = initRepo("repo")
        repo.resolve(".gitignore").writeText(".env\n")
        repo.resolve(".worktreeinclude").writeText(".env\n")
        git(repo, "add", ".gitignore", ".worktreeinclude")
        git(repo, "commit", "-m", "ignore")
        repo.resolve(".env").writeText("TOKEN=123")

        val baseSha = Git.resolveCommit(repo, "main")
        // Advance main after baseSha was resolved to prove all variants use baseSha while storing `main` as myAirBase.
        repo.resolve("later.txt").writeText("later\n")
        git(repo, "add", "later.txt")
        git(repo, "commit", "-m", "later")

        val plan = planVariantFanOut(
            preset = preset,
            variants = variants.take(2),
            mainRoot = repo,
            worktreesDir = ".claude/worktrees",
            base = "main",
            baseCommit = baseSha,
            prompt = "Implement feature",
            branchPrefix = "ABC-42-feat",
            existingBranches = listOf("main"),
            date = date,
            runId = "ab12",
        )

        createFanOutWorktrees(plan)

        for (spec in plan.specs) {
            assertTrue(spec.worktreePath.exists())
            assertEquals(baseSha, Git.resolveCommit(spec.worktreePath, "HEAD"))
            assertEquals(spec.branch, Git.headBranch(spec.worktreePath))
            assertEquals("main", Git.storedBase(repo, spec.branch))
            assertEquals("TOKEN=123", spec.worktreePath.resolve(".env").readText())
        }
    }

    @Test
    fun `createFanOutWorktrees rolls back earlier worktrees and branches when a later variant fails`() {
        val repo = initRepo("repo")
        val baseSha = Git.resolveCommit(repo, "main")
        val plan = planVariantFanOut(
            preset = preset,
            variants = variants.take(2),
            mainRoot = repo,
            worktreesDir = ".claude/worktrees",
            base = "main",
            baseCommit = baseSha,
            prompt = "Implement feature",
            branchPrefix = "ABC-99",
            existingBranches = listOf("main"),
            date = date,
            runId = "cd34",
            pathExists = { false },
        )
        // Create a conflicting directory at the 2nd worktree path right before execution to force failure mid-batch.
        val second = plan.specs[1].worktreePath.createDirectories()
        second.resolve("blocker.txt").writeText("x")

        assertThrows<GitFailure> { createFanOutWorktrees(plan) }

        // The 1st worktree and its branch must be cleanly rolled back.
        assertFalse(plan.specs[0].worktreePath.exists())
        val branches = git(repo, "for-each-ref", "--format=%(refname:short)", "refs/heads").lines().toSet()
        assertEquals(setOf("main"), branches)
        assertEquals(listOf(repo.normalize()), Git.listWorktrees(repo, prune = false).map { it.path.normalize() })
    }
}
