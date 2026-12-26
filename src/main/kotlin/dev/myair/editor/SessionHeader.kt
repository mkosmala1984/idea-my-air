package dev.myair.editor

import dev.myair.store.DEFAULT_PROFILE
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.JBUI
import dev.myair.claude.CacheLevel
import dev.myair.claude.ClaudeSession
import dev.myair.claude.ColdCause
import dev.myair.claude.ContextLevel
import dev.myair.claude.cacheState
import dev.myair.claude.contextMeter
import dev.myair.claude.formatTokens
import dev.myair.claude.formatUsd
import dev.myair.claude.subagentTokens
import dev.myair.toolwindow.briefCount
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.GraphicsUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.datatransfer.StringSelection
import java.awt.event.HierarchyEvent
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.JPanel
import javax.swing.Timer

/** Compact context-window meter shown in [SessionHeader]: short label [text], warning [level], and HTML [tooltip]. */
data class HeaderMeter(val text: String, val level: ContextLevel, val tooltip: String)

/**
 * What the bar above a session tab's content says: the session's [title], the [dir] it works in now, coloured as its
 * [project], the [branch] the last refresh found there, what it is for ([about]), its brief's [count], its [profile] (null
 * for default), and its context [meter].
 */
data class HeaderText(
    val title: String,
    val project: Path,
    val dir: Path,
    val branch: String?,
    val about: String?,
    val count: String?,
    val profile: String?,
    val meter: HeaderMeter? = null,
)

/** Compact context-window badge and breakdown tooltip for [session], or null when no usage has been scanned. */
fun headerMeter(session: ClaudeSession): HeaderMeter? {
    val meter = contextMeter(session) ?: return null
    val usage = session.usage ?: return null
    val cap = formatTokens(meter.window.capacity)
    val text = when {
        meter.compactedSinceLastReply -> "Compacted · $cap"
        meter.level == ContextLevel.CRITICAL -> "⚠ ${formatTokens(meter.contextTokens)}/$cap (${meter.percent}%)"
        else -> "${formatTokens(meter.contextTokens)}/$cap (${meter.percent}%)"
    }
    val lines = buildList {
        if (meter.compactedSinceLastReply) {
            val pre = meter.lastCompactionPreTokens?.let { " (was ${formatTokens(it)})" }.orEmpty()
            add("Context: compacted$pre · window $cap")
        } else {
            val suffix = if (meter.window.explicit1m || meter.window.inferred1m) " (1M)" else ""
            add("Context: ${formatTokens(meter.contextTokens)} / $cap (${meter.percent}%)$suffix")
        }
        meter.cacheHitPercent?.let { add("Cache hit: $it%") }
        meter.estimatedCostUsd?.let { add("Est. API cost: ${formatUsd(it)}") }
        add(
            "Tokens (${usage.apiCalls} calls): ${formatTokens(usage.inputTokens)} in · " +
                "${formatTokens(usage.outputTokens)} out · ${formatTokens(usage.cacheReadTokens)} cache read · " +
                "${formatTokens(usage.cacheCreationTokens)} cache write",
        )
        val sub = subagentTokens(session)
        if (sub > 0L) add("Subagents: ${formatTokens(sub)} tokens")
        if (meter.compactions > 0) {
            val pre = meter.lastCompactionPreTokens?.let { " (last at ${formatTokens(it)})" }.orEmpty()
            add("Compactions: ${meter.compactions}$pre")
        }
        when (meter.level) {
            ContextLevel.CRITICAL -> add("Near auto-compaction — consider Distill & Continue")
            ContextLevel.HIGH -> add("Heavy context — consider Distill & Continue")
            ContextLevel.NORMAL -> {}
        }
    }
    return HeaderMeter(text, meter.level, html(lines))
}

/** The badge of the prompt cache; [changesIn]: when it says something else by itself, null when it does not. */
data class HeaderCache(val badge: HeaderMeter, val changesIn: Duration?)

/** What the header says of the prompt cache of [session] at [now], null when nothing is known; the rest as [cacheState] takes it. */
fun headerCache(session: ClaudeSession, working: Boolean, chosenModel: String?, now: Instant, zone: ZoneId = ZoneId.systemDefault()): HeaderCache? {
    val state = cacheState(session, working, chosenModel, now) ?: return null
    val left = state.left
    val minutes = left?.let { if (it < Duration.ofMinutes(1)) "<1m" else "${it.toMinutes()}m" }
    val text = when (state.level) {
        CacheLevel.HOT -> if (minutes == null) "Cache hot" else "Cache $minutes"
        CacheLevel.EXPIRING -> "⚠ Cache $minutes"
        CacheLevel.COLD -> "Cache cold"
    }
    val today = now.atZone(zone).toLocalDate()
    fun clock(at: Instant) = at.atZone(zone).let { (if (it.toLocalDate() == today) CLOCK else DAY_AND_CLOCK).format(it) }
    val whole = "the whole context (${formatTokens(session.usage!!.contextTokens)} tokens)"
    val usageLimit = "which counts more towards the usage limit"
    val lifetime = if (state.cache.lifetimeMinutes == 60L) "1 hour" else "${state.cache.lifetimeMinutes} minutes"
    val lines = buildList {
        add(
            when (state.cause) {
                null -> if (left == null) "Prompt cache: hot, renewed by every request while Claude works" else "Prompt cache: hot, $minutes left"
                ColdCause.EXPIRED -> "Prompt cache: cold, expired ${clock(state.cache.expires)}"
                ColdCause.COMPACTED -> "Prompt cache: cold, the conversation was compacted"
                ColdCause.MODEL_CHANGED -> "Prompt cache: cold, the model was changed and each has a cache of its own"
            },
        )
        add("Last request: ${clock(state.cache.renewed)}")
        if (left != null) add("Expires: ${clock(state.cache.expires)}")
        add("Lifetime: $lifetime from the start of the last request")
        add(
            when (state.cause) {
                null -> "Once it is cold, the next message reads $whole anew, $usageLimit."
                ColdCause.COMPACTED -> "The next message reads the compacted conversation anew, $usageLimit."
                else -> "The next message reads $whole anew, $usageLimit."
            },
        )
    }
    val level = if (state.level == CacheLevel.EXPIRING) ContextLevel.HIGH else ContextLevel.NORMAL
    // Past the full minute, or the badge would say the same once more.
    return HeaderCache(HeaderMeter(text, level, html(lines)), left?.let { Duration.ofMillis(it.toMillis() % 60_000 + 1) })
}

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_AND_CLOCK = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.ENGLISH)

internal fun html(lines: List<String>) = lines.joinToString("<br>", "<html>", "</html>") { StringUtil.escapeXmlEntities(it) }

/** [about] is the brief's goal, else its task in progress (a Desktop plan has no goal). */
fun headerText(session: ClaudeSession, branch: String?) = HeaderText(
    session.title, session.project, session.workDir, branch, session.brief?.let { it.goal ?: it.current?.content }, briefCount(session.brief),
    session.profile.takeIf { it != DEFAULT_PROFILE }, headerMeter(session),
)

private val METER_HIGH_FG = JBColor(0xB45309, 0xFBBF24)
private val METER_HIGH_BG = JBColor(0xFEF3C7, 0x3D2E14)
private val METER_CRITICAL_FG = JBColor(0xB91C1C, 0xF87171)
private val METER_CRITICAL_BG = JBColor(0xFEE2E2, 0x3F1B1B)

/** A label or pill for a [HeaderMeter] at the right of [SessionHeader], ahead of its action buttons. */
private class MeterBadge : JBLabel() {
    private var bgFill: Color? = null

    init {
        isOpaque = false
        font = JBUI.Fonts.smallFont()
        border = JBUI.Borders.empty(2, 6)
        isVisible = false
    }

    fun show(meter: HeaderMeter?) {
        if (meter == null) {
            isVisible = false
            text = ""
            toolTipText = null
            bgFill = null
            return
        }
        isVisible = true
        text = meter.text
        toolTipText = meter.tooltip
        when (meter.level) {
            ContextLevel.NORMAL -> {
                foreground = SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor
                bgFill = null
            }
            ContextLevel.HIGH -> {
                foreground = METER_HIGH_FG
                bgFill = METER_HIGH_BG
            }
            ContextLevel.CRITICAL -> {
                foreground = METER_CRITICAL_FG
                bgFill = METER_CRITICAL_BG
            }
        }
    }

    override fun paintComponent(g: Graphics) {
        val fill = bgFill
        if (fill != null) {
            val g2 = g.create() as Graphics2D
            try {
                GraphicsUtil.setupAAPainting(g2)
                val arc = JBUI.scale(8)
                g2.color = fill
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            } finally {
                g2.dispose()
            }
        }
        super.paintComponent(g)
    }
}

/**
 * The bar above a session tab's content, so the tab says which session it shows, where that session works and what it is
 * for; [actions] are buttons at its right. A click on the branch gives its name to [copy], one on the directory gives that to [openFolder].
 */
class SessionHeader(
    actions: List<AnAction>,
    copy: (String) -> Unit = { CopyPasteManager.getInstance().setContents(StringSelection(it)) },
    openFolder: (Path) -> Unit = { RevealFileAction.openDirectory(it) },
    private val repaintLater: () -> Unit,
) : JPanel(BorderLayout()) {
    private val first = HeaderRow(copy, openFolder)
    private val watch = WorkTreeWatch { showFirst() }
    private var text: HeaderText? = null
    private val second = SimpleColoredComponent()
    private val meterBadge = MeterBadge()
    private val cacheBadge = MeterBadge()
    private var cacheAt: (Instant) -> HeaderCache? = { null }

    /** Moves the minutes of [cacheBadge] on, only while the header is on the screen. */
    private val cacheTimer = Timer(0) { updateCache() }.apply { isRepeats = false }
    private val actionButtons = actions.map { ActionButton(it, it.templatePresentation.clone(), PLACE, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE) }

    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 12))
        second.isOpaque = false
        second.ipad = JBUI.emptyInsets()
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(first, BorderLayout.NORTH)
            add(second, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(GAP), 0)).apply {
            isOpaque = false
            add(cacheBadge)
            add(meterBadge)
            actionButtons.forEach { add(it) }
        }
        // Kept at the top, beside the title, when the goal adds a second line.
        add(JPanel(BorderLayout()).apply { isOpaque = false; add(buttons, BorderLayout.NORTH) }, BorderLayout.EAST)
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                updateCache()
                watch.showing(isShowing)
            }
        }
    }

    private companion object {
        const val PLACE = "MyAirSessionHeader"
        const val TITLE_ROOM = 120
        const val GAP = 4
    }

    /** Shows the badge [at] gives for the present moment, and again when it says something else. */
    fun showCache(at: (Instant) -> HeaderCache?) {
        cacheAt = at
        updateCache()
    }

    override fun doLayout() {
        fitCache()
        super.doLayout()
    }

    /** In a narrow tab the title goes before the cache. */
    private fun fitCache() {
        val shown = listOf(cacheBadge) + listOf(meterBadge).filter { it.isVisible } + actionButtons
        val taken = shown.sumOf { it.preferredSize.width + JBUI.scale(GAP) } + insets.left + insets.right
        cacheBadge.isVisible = cacheBadge.text.isNotEmpty() && width >= taken + JBUI.scale(TITLE_ROOM)
    }

    private fun updateCache() {
        cacheTimer.stop()
        val cache = cacheAt(Instant.now())
        cacheBadge.show(cache?.badge)
        fitCache()
        val delay = cache?.changesIn ?: return
        if (!isShowing) return
        cacheTimer.initialDelay = delay.toMillis().toInt()
        cacheTimer.start()
    }

    /** Shows [text]; [sign] is another whenever the session did something, after which its work tree is read again. */
    fun show(text: HeaderText, sign: Any?) {
        this.text = text
        watch.follow(text.dir, sign)
        showFirst()
        second.clear()
        second.isVisible = text.about != null
        text.about?.let { second.append(it, SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        toolTipText = text.about
        meterBadge.show(text.meter)
        actionButtons.forEach { it.update() }
        revalidate()
        repaint()
    }

    private fun showFirst() {
        val text = checkNotNull(text) { "nothing shown yet" }
        first.show(text, watch.of(text.dir), projectColor(text.project, repaintLater) ?: SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor)
    }
}
