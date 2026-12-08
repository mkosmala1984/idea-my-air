package dev.myair.botview

import com.intellij.openapi.project.Project
import dev.myair.bots.BotService
import dev.myair.tabs.TabsSync

object BotOpener {
    /**
     * Focuses the bot's tab where its manager already shows (another IDE), else opens it in [project].
     * A bot whose `bot.json` cannot be read names no manager; its tab opens here and explains why.
     */
    fun open(project: Project, folderId: String) {
        val manager = requireNotNull(BotService.getInstance().bots[folderId]) { "folder $folderId has no bot" }.getOrNull()?.manager?.session
        if (manager != null && TabsSync.getInstance().focusElsewhere(manager)) return
        BotTabs.getInstance().tabs.openHere<BotEditor>(project, folderId)
    }
}
