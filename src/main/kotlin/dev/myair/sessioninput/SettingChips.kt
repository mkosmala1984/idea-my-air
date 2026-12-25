package dev.myair.sessioninput

import com.intellij.icons.AllIcons
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.myair.editor.CLAUDE_ICON
import dev.myair.prompt.Chip
import dev.myair.prompt.choose
import dev.myair.sessionview.ClaudeEnded
import dev.myair.sessionview.ModelChoice
import dev.myair.sessionview.SessionProcess
import dev.myair.store.MODE_FLAG
import dev.myair.store.modeFlagValue
import java.awt.FlowLayout
import java.util.concurrent.CompletableFuture
import javax.swing.JComponent

/** What the session runs with, each null until claude says it. */
data class RunningSettings(val models: List<ModelChoice>, val model: String?, val effort: String?, val mode: String?) {
    /** The entry of [model]; `default` stands for another entry's model, whose name says more. */
    val choice: ModelChoice? = models.filter { it.resolved == model || it.value == model }.let { all -> all.firstOrNull { it.value != "default" } ?: all.firstOrNull() }

    val modelText: String get() = choice?.displayName ?: model ?: "Model"

    val effortText: String get() = "Effort: ${effort?.replaceFirstChar(Char::uppercase) ?: "none"}"

    /** Why the effort cannot be changed now, null when it can. */
    val noEffort: String? get() = when {
        model == null -> "Not known yet"
        choice == null -> "Claude does not say which effort levels $model has"
        choice.efforts.isEmpty() -> "$modelText has no effort levels"
        else -> null
    }
}

/** The flags of `claude`, with values, for what [now] has another way than the session started with ([first]). */
fun changedFlags(first: RunningSettings, now: RunningSettings): Map<String, String> = buildMap {
    fun flag(name: String, was: String?, value: String?) { if (was != null && value != null && was != value) put(name, value) }
    flag("--model", first.model, now.model)
    flag("--effort", first.effort, now.effort)
    flag(MODE_FLAG, first.mode?.let(::modeFlagValue), now.mode?.let(::modeFlagValue))
}

/**
 * The chips for the model, effort and permission mode of the running [process]. A chip shows a change once claude took it;
 * [failed] tells what it answered otherwise. [edt] runs what a reply brings. [chosen] is told the flags that give the
 * session's next process the same settings, whenever they may have changed.
 */
internal class SettingChips(private val edt: (() -> Unit) -> Unit, private val failed: (String) -> Unit, private val chosen: (Map<String, String>) -> Unit) {
    private var process: SessionProcess? = null
    private var now = RunningSettings(emptyList(), null, null, null)

    /** What this process started with, as far as it has told. */
    private var first = now
    private var startedWith = emptyMap<String, String>()

    private val model = Chip(CLAUDE_ICON) { chip ->
        choose(chip, now.models, now.choice, { it.displayName }, { it.description }, above = true) { picked ->
            change(chip, process!!.setModel(picked.value)) { model -> update(now.copy(model = model)); refresh() }
        }
    }
    private val effort = Chip(AllIcons.Actions.ProfileCPU) { chip ->
        choose(chip, now.choice!!.efforts, now.effort, { it.replaceFirstChar(Char::uppercase) }, above = true) { picked ->
            change(chip, process!!.setEffort(picked)) { update(now.copy(effort = picked)) }
        }
    }
    private val mode = Chip(AllIcons.Nodes.Padlock) { chip ->
        choose(chip, (PERMISSION_MODES.keys + listOfNotNull(now.mode)).toList(), now.mode, ::modeLabel, above = true) { picked ->
            change(chip, process!!.setPermissionMode(picked)) { mode -> update(now.copy(mode = mode)) }
        }
    }

    /** The model claude said last, null until it did. */
    val runningModel: String? get() = now.model

    /** What claude said the session runs with, also once it has ended. */
    val running: RunningSettings get() = now

    // The gap above the first row puts it on the line of the buttons beside it.
    val component: JComponent = clear(WrapLayout(FlowLayout.LEFT, JBUI.scale(2), JBUI.scale(3))).apply { add(model); add(effort); add(mode) }

    init {
        update(now)
    }

    fun started(process: SessionProcess, models: List<ModelChoice>, mode: String?, startedWith: Map<String, String>) {
        this.process = process
        this.startedWith = startedWith
        first = RunningSettings(models, null, null, mode)
        update(first)
        refresh()
    }

    fun ended() {
        process = null
        update(now)
    }

    fun modeIs(mode: String) = update(now.copy(mode = mode))

    fun modelIs(model: String) = update(now.copy(model = model))

    /** Asks claude what it works with: `/model` and `/effort` change it as the chips do. */
    fun refresh() {
        val asked = process ?: return
        asked.settings().whenComplete { settings, e ->
            edt {
                if (process !== asked) return@edt
                if (e == null) {
                    first = first.copy(model = first.model ?: settings.model, effort = first.effort ?: settings.effort)
                    update(now.copy(model = settings.model, effort = settings.effort))
                } else if (!isEnd(e)) failed("Cannot read the session's settings: ${words(e)}")
            }
        }
    }

    private fun <T> change(chip: Chip, reply: CompletableFuture<T>, done: (T) -> Unit) {
        val asked = process
        chip.isEnabled = false
        reply.whenComplete { value, e ->
            edt {
                if (process !== asked) return@edt
                update(now)
                if (e == null) done(value) else if (!isEnd(e)) failed(words(e))
            }
        }
    }

    private fun update(new: RunningSettings) {
        now = new
        val running = process != null
        if (running) chosen(startedWith + changedFlags(first, now))
        model.text = new.modelText
        model.isEnabled = running && new.models.isNotEmpty()
        model.toolTipText = "Model"
        effort.text = new.effortText
        effort.isEnabled = running && new.noEffort == null
        effort.toolTipText = new.noEffort ?: "Effort, for this session only"
        mode.text = "Mode: ${new.mode?.let(::modeLabel) ?: "?"}"
        mode.isEnabled = running
        mode.toolTipText = "Which tools run without asking"
        component.revalidate()
        component.repaint()
    }
}

/** The request failed only because the process is gone, which shows by itself. */
internal fun isEnd(e: Throwable): Boolean = generateSequence(e) { it.cause }.last() is ClaudeEnded

/** The message of what made a future fail. */
internal fun words(e: Throwable): String = generateSequence(e) { it.cause }.last().let { it.message ?: it.toString() }
