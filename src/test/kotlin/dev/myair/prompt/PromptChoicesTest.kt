package dev.myair.prompt

import dev.myair.store.Preset
import dev.myair.store.Variant
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import kotlin.test.assertEquals

class PromptChoicesTest {
    private val review = Preset("Review", "sonnet", "high", "E:/dev/shop", worktree = true, base = "origin/main")
    private val presets = listOf(DEFAULT_PRESET, review)

    @Test
    fun `a configuration without a model or effort starts with opus and medium`() {
        assertEquals(Choice(DEFAULT_PRESET, "opus", "medium", false), choiceOf(DEFAULT_PRESET))
        assertEquals(Choice(review, "sonnet", "high", true), choiceOf(review))
    }

    @Test
    fun `a configuration with model and effort pairs starts with its first, and the started preset has no pairs`() {
        val pick = Preset("Pick", variants = listOf(Variant(effort = "low"), Variant("fable", "max")))
        assertEquals(Choice(pick, "opus", "low", false), choiceOf(pick))
        assertEquals(Preset("Pick", "fable", "high"), choiceOf(pick).copy(model = "fable", effort = "high").toPreset(null))
    }

    @Test
    fun `a configuration picked for a session of an existing worktree leaves it there unless it brings a place of its own`() {
        val opened = choiceOf(DEFAULT_PRESET).copy(existing = true, project = "E:/dev/app")
        val haiku = Preset("Haiku", "haiku", "low")
        assertEquals(Choice(haiku, "haiku", "low", false, project = "E:/dev/app", existing = true), inPlaceOf(opened, choiceOf(haiku)))
        assertEquals(choiceOf(review), inPlaceOf(opened, choiceOf(review)))
        val elsewhere = Preset("Elsewhere", project = "E:/dev/shop")
        assertEquals(choiceOf(elsewhere), inPlaceOf(opened, choiceOf(elsewhere)))
    }

    @Test
    fun `the last choices win over the last configuration's own, and a gone configuration gives way to the first`() {
        assertEquals(Choice(review, "fable", "high", false), restore(presets, LastChoice("Review", "fable", null, false)))
        assertEquals(choiceOf(DEFAULT_PRESET), restore(presets, LastChoice(null, null, null, null)))
        assertEquals(Choice(DEFAULT_PRESET, "opus", "max", true), restore(presets, LastChoice("Gone", null, "max", true)))
    }

    @Test
    fun `a new branch is restored only with a worktree, and never without one`() {
        assertEquals(Choice(review, "sonnet", "high", true, newBranch = true), restore(presets, LastChoice("Review", null, null, null, true)))
        assertEquals(Choice(review, "sonnet", "high", false), restore(presets, LastChoice("Review", null, null, false, true)))
        assertEquals(Choice(DEFAULT_PRESET, "opus", "medium", true, newBranch = true).toLast().newBranch, true)
        assertThrows<IllegalArgumentException> { Choice(review, "opus", "low", false, newBranch = true) }
    }

    @Test
    fun `a draft opens on the choices it was typed with, not the last start's`() {
        val last = LastChoice("Default", "fable", "low", false)
        val typed = Choice(review, "opus", "max", true)
        assertEquals(typed, opening(presets, last, Draft("fix the test", typed.toLast(), "origin/main")))
        assertEquals(restore(presets, last), opening(presets, last, null))
        assertThrows<IllegalArgumentException> { Draft(" ", last, null) }
    }

    @Test
    fun `the started preset carries the choices, and a base only in a worktree`() {
        assertEquals(review.copy(model = "opus", effort = "low", base = "feature"), Choice(review, "opus", "low", true).toPreset("feature"))
        assertEquals(review.copy(worktree = false, base = null), Choice(review, "sonnet", "high", false).toPreset("feature"))
        assertEquals(review.copy(base = null), choiceOf(review).toPreset(null))
    }

    @Test
    fun `an existing worktree starts in its folder, with no new worktree nor base`() {
        val existing = Choice(review, "sonnet", "high", false, existing = true)
        val dir = Path.of("E:/dev/shop/.claude/worktrees/fix")
        assertEquals(review.copy(worktree = false, base = null, project = dir.toString()), existing.toPreset("origin/main", dir))
        assertThrows<IllegalArgumentException> { existing.toPreset(null) }
        assertThrows<IllegalArgumentException> { Choice(review, "sonnet", "high", false).toPreset(null, dir) }
        assertThrows<IllegalArgumentException> { Choice(review, "sonnet", "high", true, existing = true) }
    }

    @Test
    fun `an existing worktree is restored only without a new one`() {
        assertEquals(Choice(review, "sonnet", "high", false, existing = true), restore(presets, LastChoice("Review", null, null, false, existing = true)))
        assertEquals(choiceOf(review), restore(presets, LastChoice("Review", null, null, null, existing = true)))
        assertEquals(true, Choice(DEFAULT_PRESET, "opus", "medium", false, existing = true).toLast().existing)
    }

    @Test
    fun `an unknown effort is refused`() {
        assertThrows<IllegalArgumentException> { Choice(DEFAULT_PRESET, "opus", "turbo", false) }
    }

    @Test
    fun `tags the current, default and recent branches, in that order`() {
        assertEquals("current", branchTag("main", "main", "main", listOf("main")))
        assertEquals("default", branchTag("main", "feature", "main", emptyList()))
        assertEquals("recent", branchTag("feature", null, "main", listOf("feature")))
        assertEquals(null, branchTag("other", "feature", "main", listOf("feature")))
    }

    @Test
    fun `names an alias as Claude's model and leaves a full name alone`() {
        assertEquals("Claude Opus", modelLabel("opus"))
        assertEquals("claude-opus-5-5", modelLabel("claude-opus-5-5"))
    }

    @Test
    fun `opening message of a configuration`() {
        assertEquals("/code-review ", openingMessage(Preset("R", prompt = "/code-review")))
        assertEquals("", openingMessage(Preset("P")))
    }

    @Test
    fun `switch replaces an empty or untouched message`() {
        val a = Preset("A", prompt = "/a")
        val b = Preset("B", prompt = "/b")
        assertEquals("/b ", switchedMessage("", a, b))
        assertEquals("/b ", switchedMessage("/a ", a, b))
        assertEquals("", switchedMessage("/a ", a, Preset("C")))
    }

    @Test
    fun `switch keeps edited text`() {
        val a = Preset("A", prompt = "/a")
        assertEquals("/a 106", switchedMessage("/a 106", a, Preset("B", prompt = "/b")))
        assertEquals("own words", switchedMessage("own words", a, Preset("B", prompt = "/b")))
    }

    @Test
    fun `project list has no repeats`() {
        assertEquals(
            listOf("E:/a", "E:/b", "E:/c"),
            projectChoices(null, listOf("E:/a", "E:/b"), listOf("E:\\a", "e:/B", "E:/c", "E:/gone")) { it != "E:/gone" },
        )
    }

    @Test
    fun `the configuration's own project leads the list, even when neither open nor recent`() {
        assertEquals(listOf("E:/own", "E:/a"), projectChoices("E:/own", listOf("E:/a"), emptyList()) { true })
        assertEquals(listOf("e:/A", "E:/c"), projectChoices("e:/A", listOf("E:/a"), listOf("E:/c")) { true })
    }

    @Test
    fun `a last project that is gone is forgotten, the configuration's own taking its place`() {
        val last = LastChoice("P", null, null, null, project = "E:/gone")
        assertEquals(null, last.present { false }.project)
        assertEquals("E:/gone", last.present { true }.project)
    }

    @Test
    fun `a directory is named by its last part, a drive root by itself`() {
        assertEquals("my-air", dirName(Path.of("E:/dev/my-air")))
        assertEquals("E:\\", dirName(Path.of("E:\\")))
    }

    @Test
    fun `the project is a choice like the model`() {
        val own = Preset("P", project = "E:/p")
        val presets = listOf(DEFAULT_PRESET, own)
        assertEquals("E:/q", restore(presets, LastChoice("P", null, null, null, project = "E:/q")).project)
        assertEquals(null, restore(presets, LastChoice("P", null, null, null)).project)
        assertEquals("E:/q", Choice(own, "opus", "low", false, project = "E:/q").toLast().project)
        assertEquals("E:/x", choiceOf(own).copy(project = "E:/x").toPreset(null).project)
        assertEquals("E:/p", choiceOf(own).toPreset(null).project)
    }

    @Test
    fun `the plan toggle is restored from the last start and a draft`() {
        assertEquals(true, restore(presets, LastChoice("Review", null, null, null, plan = true)).plan)
        assertEquals(false, restore(presets, LastChoice("Review", null, null, null)).plan)
        assertEquals(true, Choice(review, "opus", "low", false, plan = true).toLast().plan)
    }

    @Test
    fun `toPreset carries the chosen profile`() {
        assertEquals("work", choiceOf(DEFAULT_PRESET).copy(profile = "work").toPreset(null).profile)
        assertEquals(null, choiceOf(DEFAULT_PRESET).toPreset(null).profile)
    }

    @Test
    fun `a draft keeps its profile`() {
        val chosen = choiceOf(review).copy(profile = "work")
        assertEquals("work", restore(presets, Draft("text", chosen.toLast(), null).choice).profile)
        assertEquals("default", restore(presets, chosen.toLast().copy(profile = null)).profile)
    }

    @Test
    fun `choosing a configuration takes its profile`() {
        assertEquals("work", choiceOf(review.copy(profile = "work")).profile)
        assertEquals("default", choiceOf(review).profile)
    }

    @Test
    fun `fanOut enforces separate worktrees, clears plan and existing, and resets on presets without variants`() {
        val multi = Preset("Multi", variants = listOf(Variant("opus", "high"), Variant("sonnet", "medium")))
        val enabled = choiceOf(multi).copy(plan = true, existing = true).withFanOut(true)
        assertEquals(true, enabled.fanOut)
        assertEquals(true, enabled.worktree)
        assertEquals(false, enabled.existing)
        assertEquals(false, enabled.plan)
        assertEquals(true, enabled.toLast().fanOut)

        val restored = restore(listOf(DEFAULT_PRESET, multi), LastChoice("Multi", null, null, worktree = false, plan = true, fanOut = true))
        assertEquals(true, restored.fanOut)
        assertEquals(true, restored.worktree)
        assertEquals(false, restored.plan)

        // Preset without variants ignores stored fanOut.
        val noVariants = restore(presets, LastChoice("Review", null, null, worktree = false, fanOut = true))
        assertEquals(false, noVariants.fanOut)

        assertThrows<IllegalArgumentException> { choiceOf(DEFAULT_PRESET).withFanOut(true) }
        assertThrows<IllegalArgumentException> { Choice(multi, "opus", "high", worktree = false, fanOut = true) }
        assertThrows<IllegalArgumentException> { Choice(multi, "opus", "high", worktree = true, plan = true, fanOut = true) }
    }
}
