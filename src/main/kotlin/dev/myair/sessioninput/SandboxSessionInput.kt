package dev.myair.sessioninput

import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.FrameWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.myair.editor.claudeExecutable
import dev.myair.editor.projectBase
import dev.myair.sessionview.LimitWindow
import dev.myair.sessionview.ModelLimit
import dev.myair.sessionview.SessionHost
import dev.myair.sessionview.SessionStart
import dev.myair.sessionview.TextItem
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.UsageLimits
import dev.myair.sessionview.streamArgs
import dev.myair.sessionview.streamEnv
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Homes
import dev.myair.store.MODE_FLAG
import dev.myair.store.SessionSettingsStore
import dev.myair.store.Profile
import dev.myair.store.ProfileStore
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import javax.swing.JPanel

private const val ACTION = "dev.myair.TrySessionInput"
private const val STAND_IN = "dev.myair.PasteStandInImage"
private const val STAND_IN_COPY = "dev.myair.CopyToStandIn"
private const val STAND_IN_LIMITS = "dev.myair.StandInLimits"

/** Adds Tools › Try Session Input, Paste Stand-in Image, Copy to Stand-in and Stand-in Limits, and only in the sandbox `runIde` starts, whose task sets `myair.sandbox`. */
internal class SandboxStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (!System.getProperty("myair.sandbox").toBoolean()) return
        val actions = ActionManager.getInstance()
        synchronized(SandboxStartup::class.java) {
            if (actions.getAction(ACTION) != null) return
            val action = TrySessionInputAction()
            actions.registerAction(ACTION, action)
            val paste = StandInImageAction()
            actions.registerAction(STAND_IN, paste)
            val copy = StandInCopyAction()
            actions.registerAction(STAND_IN_COPY, copy)
            val limits = StandInLimitsAction()
            actions.registerAction(STAND_IN_LIMITS, limits)
            (actions.getAction("ToolsMenu") as DefaultActionGroup).apply { add(action); add(paste); add(copy); add(limits) }
        }
    }
}

/** From now on what is copied in a session view, by a button or by being selected, goes to the log and not to the clipboard. */
private class StandInCopyAction : DumbAwareAction("Copy to Stand-in") {
    override fun actionPerformed(e: AnActionEvent) {
        val log = thisLogger()
        copyOut = { log.info("Copied to the stand-in: \"$it\"") }
        log.info("Copies go to the stand-in from now on")
    }
}

/** Shows the next of some drawn-up limits of the default profile's account, until claude tells the real ones; the last is an account without limits. */
private class StandInLimitsAction : DumbAwareAction("Stand-in Limits") {
    private var next = 0

    override fun actionPerformed(e: AnActionEvent) {
        val now = Instant.now()
        fun limits(fiveHour: Int, week: Int, left: Duration = Duration.ofHours(2)) = UsageLimits(
            LimitWindow(fiveHour, now + left), LimitWindow(week, now + Duration.ofDays(3)), listOf(ModelLimit("Fable", LimitWindow(week / 2, now + Duration.ofDays(3)))), now,
        )
        val stages = listOf(limits(85, 12), limits(97, 85), limits(41, 97), limits(100, 30), limits(85, 12, Duration.ofSeconds(15)), null)
        val shown = stages[next++ % stages.size]
        accountLimits(ProfileStore.getInstance().default).tell(shown)
        thisLogger().info("Stand-in limits: $shown")
    }
}

/** From now on Ctrl+V in a message field pastes a drawn image, as a screenshot tool would leave one in the clipboard. */
private class StandInImageAction : DumbAwareAction("Paste Stand-in Image") {
    override fun actionPerformed(e: AnActionEvent) {
        val image = BufferedImage(320, 160, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply { color = Color.RED; fillRect(0, 0, 160, 160); color = Color.BLUE; fillRect(160, 0, 160, 160); dispose() }
        }
        clipboard = {
            object : Transferable {
                override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
                override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
                override fun getTransferData(flavor: DataFlavor) = image
            }
        }
    }
}

/** A window with a [SessionInput] on a real session of haiku in the project's directory, its thread told as plain text. */
private class TrySessionInputAction : DumbAwareAction("Try Session Input") {
    override fun actionPerformed(e: AnActionEvent) {
        val project = checkNotNull(e.project)
        val frame = FrameWrapper(project, title = "Try Session Input")
        val trial = Trial(projectBase(project), frame)
        frame.component = trial.panel
        frame.preferredFocusedComponent = trial.input.focusTarget
        frame.show()
        ApplicationManager.getApplication().executeOnPooledThread { trial.start(resume = false) }
    }
}

private class Trial(private val dir: Path, parent: Disposable) {
    private val session = UUID.randomUUID().toString()
    private val thread = JBTextArea().apply { isEditable = false; lineWrap = true; border = JBUI.Borders.empty(12) }
    val input = SessionInput(dir, session, SessionDrafts(Homes.myAir.resolve("drafts")), SessionSettingsStore.getInstance(), accountLimits(ProfileStore.getInstance().default), parent)
    private var host: SessionHost? = null
    val panel = JPanel(BorderLayout()).apply {
        preferredSize = JBUI.size(1000, 760)
        add(clear(FlowLayout(FlowLayout.LEFT)).apply {
            add(button("End session") { host!!.close() })
            add(button("Resume session") { host!!.process.ended.thenRun { onEdt { ApplicationManager.getApplication().executeOnPooledThread { start(resume = true) } } } })
        }, BorderLayout.NORTH)
        add(JBScrollPane(thread), BorderLayout.CENTER)
        add(input, BorderLayout.SOUTH)
    }

    init {
        Disposer.register(parent) { host?.close() }
    }

    private fun onEdt(run: () -> Unit) = ApplicationManager.getApplication().invokeLater(run, ModalityState.any())

    fun start(resume: Boolean) {
        lateinit var started: SessionHost
        val listener = object : SessionHost.Listener by input {
            override fun changed(changes: List<ThreadChange>) {
                input.changed(changes)
                val text = started.turns.joinToString("\n\n") { turn ->
                    "> ${turn.prompt?.text} [images ${turn.prompt?.images?.size}] ${turn.state}\n" + turn.items.joinToString("\n") {
                        when (it) {
                            is TextItem -> it.markdown
                            is ToolItem -> "${it.name} ${it.state}: ${it.summary}"
                            else -> it.toString()
                        }
                    }
                }
                onEdt { thread.text = text; thread.caretPosition = text.length }
            }

            // Delegation leaves out what the interface has a body for.
            override fun modeChanged(mode: String) = input.modeChanged(mode)
            override fun limitsTold(line: JsonObject) = input.limitsTold(line)
        }
        started = SessionHost(listener) { problem, cause -> logger<SessionInput>().warn(problem, cause) }
        host = started
        ApplicationManager.getApplication().invokeAndWait({ input.attach(started, session) }, ModalityState.any())
        // The sandbox may have a home of its own, claude has the user's.
        if (resume) Path.of(System.getenv("USERPROFILE"), ".claude", "projects").listDirectoryEntries().map { it.resolve("$session.jsonl") }.single { it.exists() }.let(started::load)
        val start = if (resume) SessionStart.Resume(session) else SessionStart.New(session)
        val settings = mapOf("--model" to "haiku", MODE_FLAG to "manual")
        val command = listOf(claudeExecutable().path) + streamArgs(start, settings.flatMap { (flag, value) -> listOf(flag, value) } + listOf("--setting-sources", "", "--strict-mcp-config"))
        started.start(command, dir, streamEnv(Profile(DEFAULT_PROFILE, dir))).whenComplete { capabilities, e ->
            if (e == null) input.started(capabilities, settings) else input.failed(words(e))
        }
    }
}
