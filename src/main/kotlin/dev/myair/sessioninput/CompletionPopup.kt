package dev.myair.sessioninput

import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.CollectionListModel
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.myair.prompt.onButtonClick
import java.awt.Dimension
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.ListSelectionModel

/** A line of the list; one not [enabled] is shown and cannot be chosen, [note] says why. */
internal data class Suggestion(val text: String, val note: String, val enabled: Boolean, val replacement: String)

/** The list over [anchor] of what can complete the message. It never takes the focus: the field passes its keys on. */
internal class CompletionPopup(private val anchor: JComponent, private val chosen: (Suggestion) -> Unit) {
    private val model = CollectionListModel<Suggestion>()
    private val list = JBList(model).apply {
        isFocusable = false
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : ColoredListCellRenderer<Suggestion>() {
            override fun customizeCellRenderer(list: JList<out Suggestion>, value: Suggestion, index: Int, selected: Boolean, hasFocus: Boolean) {
                append(value.text, if (value.enabled) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (value.note.isNotEmpty()) append("  ${value.note}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        onButtonClick { selectedValue?.let(chosen) }
    }
    private val scroll = JBScrollPane(list).apply { border = JBUI.Borders.empty(); horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER }
    private var popup: JBPopup? = null

    val isShown: Boolean get() = popup?.isVisible == true
    val selected: Suggestion? get() = if (isShown) list.selectedValue else null

    /** Shows [items] in place of those before, nothing when there are none. */
    fun show(items: List<Suggestion>) {
        if (items.isEmpty()) return hide()
        val kept = list.selectedValue?.let(items::indexOf)?.takeIf { it >= 0 } ?: 0
        model.replaceAll(items)
        list.selectedIndex = kept
        list.ensureIndexIsVisible(kept)
        list.visibleRowCount = minOf(items.size, ROWS)
        val size = Dimension(minOf(anchor.width, JBUI.scale(WIDTH)), list.preferredScrollableViewportSize.height + JBUI.scale(4))
        val place = RelativePoint(anchor, Point(0, -size.height - JBUI.scale(4)))
        val open = popup?.takeIf { it.isVisible }
        if (open != null) {
            open.size = size
            open.setLocation(place.screenPoint)
            return
        }
        scroll.preferredSize = size
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(scroll, null)
            .setRequestFocus(false).setFocusable(false).setCancelKeyEnabled(false).setCancelOnClickOutside(true).setMovable(false).setResizable(false)
            .createPopup().also { it.show(place) }
    }

    fun hide() {
        popup?.cancel()
        popup = null
    }

    fun move(by: Int) {
        list.selectedIndex = Math.floorMod(list.selectedIndex + by, model.size)
        list.ensureIndexIsVisible(list.selectedIndex)
    }

    private companion object {
        const val ROWS = 10
        const val WIDTH = 640
    }
}
