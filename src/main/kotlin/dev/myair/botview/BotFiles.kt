package dev.myair.botview

import dev.myair.editor.FolderKind
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.bots.BOT_MANAGER_FIRST_MESSAGE
import dev.myair.bots.BotService
import dev.myair.bots.botManagerPrompt
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.editor.projectBase
import dev.myair.planview.FolderTabFile
import dev.myair.planview.FolderTabFileSystem
import dev.myair.planview.FolderTabs
import dev.myair.planview.hasManagerTranscript
import dev.myair.planview.managerStart
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.BotConfig
import dev.myair.store.PlanManager
import java.nio.file.Path
import java.util.UUID

/** The tab of the bot of folder [folderId], `myair-bot://<folderId>`. */
class BotVirtualFile(folderId: String) : FolderTabFile(folderId, "Bot") {
    override val kind get() = FolderKind.BOT

    override fun getFileSystem() = BotFileSystem.instance
}

class BotFileSystem : FolderTabFileSystem(PROTOCOL, { BotTabs.getInstance().tabs.file(it) }) {
    companion object {
        const val PROTOCOL = "myair-bot"

        val instance get() = VirtualFileManager.getInstance().getFileSystem(PROTOCOL) as BotFileSystem
    }
}

/**
 * How [bot]'s manager starts: a new one in [cwd] (which is also its project) using [bot]'s profile; a stored one
 * resumes where it was stored. A new session without a transcript yet gets [BOT_MANAGER_FIRST_MESSAGE].
 */
fun botManagerStart(
    bot: BotConfig, newId: String, cwd: Path, hasTranscript: (String, String) -> Boolean,
): Pair<PlanManager, List<String>> {
    val (manager, args) = managerStart(bot.manager, newId, cwd, bot.manager?.project ?: cwd, bot.profile, hasTranscript)
    return manager to if (args.first() == "--session-id") args + listOf("--", BOT_MANAGER_FIRST_MESSAGE) else args
}

/** The tab file of each bot folder and the file of its manager session ([FolderTabs]); the manager is stored in `bot.json`. */
@Service(Service.Level.APP)
class BotTabs {
    val tabs = FolderTabs(::BotVirtualFile)

    /** The manager session's file of the bot of [folderId], kept while `SessionTerminals` has its process. */
    fun startManager(folderId: String, ideProject: Project): ClaudeSessionVirtualFile {
        ThreadingAssertions.assertEventDispatchThread()
        tabs.running(folderId)?.let { return it }
        val newId = UUID.randomUUID().toString()
        val folders = ClaudeSessionsService.getInstance().folders
        val fallbackDir = folders.startFolder(folderId)?.startDir?.let(Path::of) ?: projectBase(ideProject)
        lateinit var args: List<String>
        val manager = checkNotNull(BotService.getInstance().update(folderId) { bot ->
            val cwd = bot.dir?.let(Path::of) ?: fallbackDir
            val (manager, start) = botManagerStart(bot, newId, cwd, ::hasManagerTranscript)
            args = start
            bot.copy(manager = manager)
        }.manager)
        return tabs.managerFile(folderId, manager, newId, args)
    }

    /** Updates the stored working directory of the bot manager of [folderId], if one is stored. */
    fun updateManagerCwd(folderId: String, cwd: Path) {
        ThreadingAssertions.assertEventDispatchThread()
        BotService.getInstance().update(folderId) { bot ->
            bot.copy(manager = bot.manager?.copy(cwd = cwd))
        }
        tabs.manager(folderId)?.let { it.cwd = cwd }
    }

    /** The profile to check before the manager of [folderId] starts. */
    fun profileToCheck(folderId: String): String? =
        tabs.profileToCheck(folderId) {
            val bot = BotService.getInstance().bot(folderId)
            bot.manager?.profile ?: bot.profile
        }

    /** The bot whose manager [file] is; null for any other session's file. */
    fun botOf(file: ClaudeSessionVirtualFile): BotVirtualFile? = tabs.tabOf(file)

    /** The system prompt of [file] when it is a bot's manager, written to a file at every start of its process; else null. */
    fun managerPrompt(file: ClaudeSessionVirtualFile): String? = botOf(file)?.folderId?.let { id ->
        val bots = BotService.getInstance()
        val path = ClaudeSessionsService.getInstance().folders.pathOf(id)
        botManagerPrompt(id, path, bots.bot(id), bots.readSoul(id), bots.readMemory(id))
    }

    companion object {
        fun getInstance(): BotTabs = service()
    }
}
