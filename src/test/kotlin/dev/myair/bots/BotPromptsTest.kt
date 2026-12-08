package dev.myair.bots

import com.intellij.mcpserver.annotations.McpTool
import dev.myair.folders.SessionFolders
import dev.myair.mcp.BotMcpToolset
import dev.myair.store.BotConfig
import dev.myair.store.BotTrigger
import dev.myair.store.TriggerKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalTime

class BotPromptsTest {
    @Test
    fun `botManagerPrompt names every tool of BotMcpToolset and includes soul and memory`() {
        val tools = BotMcpToolset::class.java.declaredMethods
            .filter { it.isAnnotationPresent(McpTool::class.java) }
            .map { it.name }
            .toSet()
        assertEquals(
            setOf(
                "my_air_bot_get",
                "my_air_bot_soul_update",
                "my_air_bot_memory_update",
                "my_air_bot_triggers_apply",
                "my_air_bot_run_now",
                "my_air_bot_spawn_worker",
            ),
            tools,
        )
        val prompt = botManagerPrompt("b1", "proj/Bot: Gardener", BotConfig(worktree = true, base = "main"), "# Soul\nKeep clean", "- Uses Gradle")
        tools.forEach { assertTrue(it in prompt, "Missing tool $it in botManagerPrompt") }
        assertTrue("# Soul\nKeep clean" in prompt)
        assertTrue("- Uses Gradle" in prompt)
        assertTrue("proj/Bot: Gardener" in prompt)
    }

    @Test
    fun `botRunPrompt includes trigger metadata, soul, and memory`() {
        val trigger = BotTrigger("TR1", "Morning check", "Run tests", TriggerKind.WEEKLY, days = setOf(DayOfWeek.MONDAY), time = LocalTime.of(9, 0))
        val prompt = botRunPrompt("b1", "proj/Bot: Gardener", trigger, "# Soul\nBe brief", "- Prefers JUnit 5")
        assertTrue("TR1" in prompt)
        assertTrue("Morning check" in prompt)
        assertTrue("# Soul\nBe brief" in prompt)
        assertTrue("- Prefers JUnit 5" in prompt)
        assertTrue("my_air_bot_memory_update" in prompt)
    }

    @Test
    fun `resolveBotFolder resolves by id or path and rejects non-bot folders`() {
        val s = SessionFolders()
            .createFolder(null, "proj", "proj")
            .createFolder("proj", "b1", "Bot: Gardener")
        assertEquals("b1", resolveBotFolder(s, setOf("b1"), "b1"))
        assertEquals("b1", resolveBotFolder(s, setOf("b1"), "proj/Bot: Gardener"))
        assertThrows(IllegalArgumentException::class.java) { resolveBotFolder(s, setOf("b1"), "proj") }
        assertThrows(IllegalArgumentException::class.java) { resolveBotFolder(s, setOf("b1"), "missing") }
    }
}
