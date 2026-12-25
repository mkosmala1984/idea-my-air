package dev.myair.sessioninput

import com.google.gson.JsonObject
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.JBUI
import dev.myair.sessionview.AccountLimits
import dev.myair.sessionview.LimitWindow
import dev.myair.sessionview.UsageLimits
import dev.myair.store.Profile
import java.awt.BorderLayout
import java.awt.Container
import java.awt.FlowLayout
import java.awt.event.HierarchyEvent
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent
import javax.swing.Timer

private val accounts = ConcurrentHashMap<Profile, AccountLimits>()

/** The limits of the account [profile] is signed in to, one for all views of this IDE. */
fun accountLimits(profile: Profile): AccountLimits =
    accounts.computeIfAbsent(profile) { AccountLimits({ problem, cause -> logger<AccountLimits>().error(problem, cause) }) }

internal enum class LimitLevel { NORMAL, HIGH, CRITICAL }

internal data class LimitText(val text: String, val level: LimitLevel)

private const val HIGH = 80
private const val CRITICAL = 95

private fun level(window: LimitWindow) = when {
    window.used >= CRITICAL -> LimitLevel.CRITICAL
    window.used >= HIGH -> LimitLevel.HIGH
    else -> LimitLevel.NORMAL
}

/** What the row says of [limits] at [now], the fullest first: the widest that fits is shown. Empty when nothing is known. */
internal fun limitTexts(limits: UsageLimits?, now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<List<LimitText>> {
    val known = limits?.at(now) ?: return emptyList()
    val windows = listOfNotNull(known.fiveHour?.let { "5h" to it }, known.week?.let { "7d" to it })
    if (windows.isEmpty()) return emptyList()
    fun text(name: String, window: LimitWindow, reset: Boolean): LimitText {
        val level = level(window)
        val until = window.resets?.takeIf { reset && window.used == 100 }?.let { " until ${clock(it, now, zone)}" }.orEmpty()
        return LimitText((if (level == LimitLevel.NORMAL) "" else "⚠ ") + "$name ${window.used}%$until", level)
    }
    val (name, nearest) = windows.maxBy { it.second.used }
    return listOf(
        windows.map { text(it.first, it.second, reset = true) }, windows.map { text(it.first, it.second, reset = false) },
        listOf(text(name, nearest, reset = true)), listOf(text(name, nearest, reset = false)),
    ).distinct()
}

/** Every known window with its reset, and when claude told of them. */
internal fun limitLines(limits: UsageLimits, now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<String> {
    val known = limits.at(now)
    fun line(name: String, window: LimitWindow) = "$name: ${window.used}% used" + window.resets?.let { ", starts anew ${clock(it, now, zone)}" }.orEmpty()
    return listOfNotNull(known.fiveHour?.let { line("5-hour limit", it) }, known.week?.let { line("Weekly limit", it) }) +
        known.models.map { line("Weekly limit of ${it.model}", it.window) } + "Read ${clock(limits.read, now, zone)}"
}

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_AND_CLOCK = DateTimeFormatter.ofPattern("EEE, MMM d, HH:mm", Locale.ENGLISH)

private fun clock(at: Instant, now: Instant, zone: ZoneId) =
    at.atZone(zone).let { (if (it.toLocalDate() == now.atZone(zone).toLocalDate()) CLOCK else DAY_AND_CLOCK).format(it) }

/**
 * Shows [limits] beside Send, as much of them as [LimitsRow] has room for. It has them read when it comes into sight and,
 * while it is there, when they are due; [ask] is null while no claude runs that could be asked.
 */
internal class LimitsLabel(private val limits: AccountLimits, parent: Disposable, private val ask: () -> (() -> CompletableFuture<JsonObject>)?) : SimpleColoredComponent() {
    private var texts = emptyList<List<LimitText>>()
    private var shown = emptyList<LimitText>()

    /** Never on the screen: measures a text without a change of what is shown. */
    private val measure = SimpleColoredComponent()

    /** Takes a window away once it is over. */
    private val timer = Timer(0) { look() }.apply { isRepeats = false }

    init {
        isOpaque = false
        isVisible = false
        inFont { JBUI.Fonts.smallFont() }
        val stop = limits.listen { ApplicationManager.getApplication().invokeLater(::update, ModalityState.any()) }
        Disposer.register(parent) { stop(); timer.stop() }
        addHierarchyListener { e -> if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) comeIntoSight() }
        update()
    }

    /** The session can be asked from now on, or the user came to it. Hidden parts of a shown view count as in sight. */
    fun comeIntoSight() {
        if (parent?.isShowing != true) return timer.stop()
        ask()?.let { limits.refresh(ask = it) }
        update()
    }

    fun turnEnded() {
        ask()?.let { limits.refresh(changed = true, ask = it) }
    }

    private fun look() {
        if (parent?.isShowing != true) return
        ask()?.let(limits::askIfDue)
        update()
    }

    private fun update() {
        val now = Instant.now()
        val told = limits.told
        texts = limitTexts(told, now)
        toolTipText = told?.takeIf { texts.isNotEmpty() }?.let { limitLines(it, now) }?.joinToString("<br>", "<html>", "</html>") { StringUtil.escapeXmlEntities(it) }
        timer.stop()
        if (parent?.isShowing == true) {
            val next = told?.at(now)?.nextReset?.let { Duration.between(now, it).toMillis() + 1 } ?: LOOK_MS
            timer.initialDelay = minOf(next, LOOK_MS).toInt()
            timer.start()
        }
        parent?.parent?.revalidate()
        parent?.parent?.repaint()
    }

    /** Shows the fullest text no wider than [room], or nothing. */
    fun fit(room: Int) {
        val fitting = texts.firstOrNull { put(measure, it); measure.preferredSize.width <= room }.orEmpty()
        if (fitting != shown) {
            shown = fitting
            put(this, fitting)
        }
        if (isVisible != fitting.isNotEmpty()) isVisible = fitting.isNotEmpty()
    }

    private fun put(into: SimpleColoredComponent, texts: List<LimitText>) {
        into.font = font
        into.clear()
        texts.forEachIndexed { index, text ->
            if (index > 0) into.append(" · ", NORMAL)
            into.append(text.text, when (text.level) { LimitLevel.NORMAL -> NORMAL; LimitLevel.HIGH -> HIGH_STYLE; LimitLevel.CRITICAL -> CRITICAL_STYLE })
        }
    }

    private companion object {
        const val LOOK_MS = 60_000L
        val NORMAL = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, MUTED)
        val HIGH_STYLE = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor(0xB45309, 0xFBBF24))
        val CRITICAL_STYLE = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0xB91C1C, 0xF87171))
    }
}

/** The chips of [settings] at the left and [ending] at the right, whose [limits] get only the room the chips leave on one line. */
internal class LimitsRow(private val settings: JComponent, private val limits: LimitsLabel, private val ending: JComponent) : BorderLayout() {
    override fun layoutContainer(target: Container) {
        val chips = settings.components.filter { it.isVisible }
        val chipGap = (settings.layout as FlowLayout).hgap
        val gap = (ending.layout as FlowLayout).hgap
        val others = ending.components.filter { it.isVisible && it !== limits }
        val taken = chips.sumOf { it.preferredSize.width + chipGap } + chipGap + others.sumOf { it.preferredSize.width + gap } + 2 * gap
        limits.fit(target.width - target.insets.left - target.insets.right - taken - JBUI.scale(SPARE))
        super.layoutContainer(target)
    }

    private companion object {
        /** Between the last chip and the limits. */
        const val SPARE = 8
    }
}
