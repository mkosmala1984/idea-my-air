package dev.myair.sessioninput

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.myair.claude.SessionStatus
import dev.myair.prompt.Rounded
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JPanel

/**
 * What a background job does that runs the session shown: [status] is null while it starts, [asks] what it waits for the
 * user to answer. [stopping]: the user asked to end it.
 */
data class JobState(val status: SessionStatus?, val asks: String? = null, val stopping: Boolean = false) {
    val title: String get() = when {
        stopping -> "The background job is stopping..."
        status == null -> "This session is starting in the background"
        status == SessionStatus.WORKING -> "Claude works on this in the background"
        status == SessionStatus.NEEDS_INPUT -> asks ?: "Claude waits for you"
        else -> "This session runs in the background and is idle"
    }

    val meaning: String get() = when {
        stopping -> "The conversation goes on here in a moment."
        status == null -> "Its conversation shows here as Claude writes it."
        status == SessionStatus.WORKING -> "This view follows along. You can write to Claude in the job's terminal, or here once the job has ended."
        status == SessionStatus.NEEDS_INPUT -> "Only the job's terminal can take the answer."
        else -> "Claude keeps the job ready for about an hour after its last turn. Stop it to write here: the conversation goes on. The job's terminal takes messages too."
    }
}

/** What a job waits for, in words: [waitingFor] is the live registry's, [tool] and [summary] the only call without a result, if there is one. */
fun jobAsks(waitingFor: String?, tool: String?, summary: String): String = when {
    waitingFor == "permission prompt" -> "Claude waits for your permission" + tool?.let { " to use $it" + if (summary.isEmpty()) "" else ": ${shortened(summary, MAX_ASKED)}" }.orEmpty()
    waitingFor == "input needed" -> "Claude waits for your answer" + summary.takeIf { it.isNotEmpty() }?.let { ": ${shortened(it, MAX_ASKED)}" }.orEmpty()
    else -> "Claude waits for you" + waitingFor?.let { ": $it" }.orEmpty()
}

private const val MAX_ASKED = 300

/** Stands in the place of the message field while a background job runs the session: only its own terminal can write to it. */
class JobCard(state: JobState, openInTerminal: () -> Unit, stop: () -> Unit) : JPanel(ColumnLayout()) {
    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(10, 0, 12, 0))
        val waits = state.status == SessionStatus.NEEDS_INPUT && !state.stopping
        val idle = state.status == SessionStatus.IDLE
        add(Rounded(if (waits) ASK else CODE, JBUI.scale(14), squareTop = false, if (waits) ASK_LINE else JBColor.border()).apply {
            layout = BorderLayout(0, JBUI.scale(8))
            border = JBUI.Borders.empty(10, 14)
            add(wrapped(state.title, SessionLooks::boldFont), BorderLayout.NORTH)
            add(wrapped(state.meaning, color = MUTED), BorderLayout.CENTER)
            if (state.status != null && !state.stopping) add(jobButtons(idle, openInTerminal, stop), BorderLayout.SOUTH)
        })
    }

    /** As [SessionInput.refreshLooks]. */
    fun refreshLooks() = refreshFonts(this)
}

/** The likelier one first; below each other in a narrow tab. */
internal fun jobButtons(idle: Boolean, openInTerminal: () -> Unit, stop: () -> Unit): JPanel = clear(WrapLayout(FlowLayout.LEFT, 0, 0)).apply {
    val buttons = listOf(
        button("Open in Terminal", primary = !idle, tooltip = "Shows the job's own terminal; the job goes on") { openInTerminal() },
        button("Stop Job and Write Here", primary = idle, tooltip = "Ends the background job; the conversation goes on in this view") { stop() },
    )
    (if (idle) buttons.reversed() else buttons).forEach(::add)
}
