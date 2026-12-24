package dev.myair.store

import dev.myair.claude.trustScope
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.writeText
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The cases are those claude 2.1.358 was seen to ask in, or not, with the same folders and the same record. */
class TrustedFoldersTest {
    @TempDir
    lateinit var temp: Path
    private val root by lazy { temp.toRealPath() }
    private val home by lazy { root.resolve("home").createDirectories() }
    private val claudeJson by lazy { home.resolve(".claude.json") }
    private val default by lazy { Profile(DEFAULT_PROFILE, home.resolve(".claude")) }
    private val other by lazy { Profile("other", root.resolve("other").createDirectories()) }
    private val folders by lazy { TrustedFolders(home.resolve(".my-air/trusted-folders.json"), home, claudeJson) }
    private val repo by lazy { root.resolve("all/repo") }
    private val worktree by lazy { root.resolve("all/wt") }
    private val plain by lazy { root.resolve("all/plain") }

    @BeforeTest
    fun `a repository with a worktree and a nested repository, and a plain folder`() {
        repo.resolve("sub/deep").createDirectories()
        repo.resolve("nested/.git").createDirectories()
        plain.resolve("child").createDirectories()
        val gitDir = repo.resolve(".git/worktrees/wt").createDirectories()
        worktree.createDirectories().resolve(".git").writeText("gitdir: ${gitDir.invariantSeparatorsPathString}\n")
        gitDir.resolve("gitdir").writeText("${worktree.invariantSeparatorsPathString}/.git\n")
        gitDir.resolve("commondir").writeText("../..\n")
    }

    private fun record(file: Path, vararg trusted: Pair<Path, Boolean>) = file.writeText(
        trusted.joinToString(",", """{"projects":{""", "}}") { (path, yes) -> """"${path.invariantSeparatorsPathString}":{"hasTrustDialogAccepted":$yes}""" },
    )

    private fun starts(dir: Path, vararg trusted: Pair<Path, Boolean>): Boolean {
        record(claudeJson, *trusted)
        return folders.isTrusted(default, trustScope(dir))
    }

    @Test
    fun `claude's record of a repository covers what is in it and its worktrees, not what holds it or another repository in it`() {
        assertTrue(starts(repo, repo to true))
        assertTrue(starts(repo.resolve("sub/deep"), repo to true))
        assertTrue(starts(repo.resolve("sub/deep"), repo.resolve("sub") to true))
        assertTrue(starts(worktree, repo to true))
        assertTrue(starts(worktree, worktree to true, repo to false))
        assertFalse(starts(repo, repo.resolve("sub") to true))
        assertFalse(starts(repo, worktree to true))
        assertFalse(starts(repo, root.resolve("all") to true))
        assertFalse(starts(repo, repo to false))
        assertFalse(starts(worktree))
        assertFalse(starts(repo.resolve("nested"), repo to true))
    }

    @Test
    fun `outside a repository a trusted folder covers everything below it`() {
        assertTrue(starts(plain.resolve("child"), root.resolve("all") to true))
        assertFalse(starts(plain, plain.resolve("child") to true))
    }

    @Test
    fun `a folder that only claims to be a worktree of a trusted repository is not trusted`() {
        val stranger = root.resolve("stranger").createDirectories()
        stranger.resolve(".git").writeText("gitdir: ${repo.resolve(".git/worktrees/wt").invariantSeparatorsPathString}\n")
        assertFalse(starts(stranger, repo to true))
    }

    @Test
    fun `a yes given in a worktree holds for the repository, in its profile only, and leaves claude's file alone`() {
        assertFalse(folders.isTrusted(default, trustScope(worktree)))
        folders.trust(default, trustScope(worktree))
        folders.trust(default, trustScope(plain))
        assertTrue(folders.isTrusted(default, trustScope(repo)))
        assertTrue(folders.isTrusted(default, trustScope(plain.resolve("child"))))
        assertFalse(folders.isTrusted(other, trustScope(repo)))
        assertFalse(claudeJson.exists())
    }

    @Test
    fun `a profile has a record of its own in its directory`() {
        record(claudeJson, repo to true)
        assertFalse(folders.isTrusted(other, trustScope(repo)))
        record(other.dir.resolve(".claude.json"), repo to true)
        assertTrue(folders.isTrusted(other, trustScope(repo)))
    }

    @Test
    fun `the home folder is never recorded, as that would trust everything in it`() {
        folders.trust(default, trustScope(home))
        assertFalse(folders.isTrusted(default, trustScope(home)))
        assertEquals(false, folders.isTrusted(default, trustScope(home.resolve("x").createDirectories())))
    }
}
