package dev.myair.sessioninput

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColorChooserService
import com.intellij.ui.ColorPanel
import com.intellij.ui.ColorPickerListener
import com.intellij.ui.ComboboxSpeedSearch
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import dev.myair.MyAirSettings
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.nio.file.Path
import java.util.Locale
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.event.DocumentEvent
import kotlin.io.path.listDirectoryEntries

/** Stands for the IDE's own font in the list. */
private const val IDE_FONT = ""

/** The controls for a [SessionAppearance]. [changed] gets every choice of the user's at once, and nothing [show] puts there. */
internal class AppearanceEditor(private val changed: (SessionAppearance) -> Unit) {
    var value = SessionAppearance()
        private set
    private var syncing = false

    /** Null until they are read. */
    private var installed: List<String>? = null
    private val family = ComboBox(DefaultComboBoxModel(arrayOf(IDE_FONT))).apply {
        renderer = SimpleListCellRenderer.create("") { name -> if (name == IDE_FONT) "The IDE's font" else if (installed?.contains(name) == false) "$name (not installed)" else name }
        accessibleContext.accessibleName = "Font"
    }
    private val size = JSpinner(SpinnerNumberModel(FONT_SIZES.first, FONT_SIZES.first, FONT_SIZES.last, 1))
    private val textLight = ColorField("Text color in the light theme")
    private val textDark = ColorField("Text color in the dark theme")
    private val style = ComboBox(PromptStyle.entries.toTypedArray())
    private val bold = JBCheckBox("Bold")
    private val markdown = JBCheckBox("Formatted as Markdown")
    private val promptLight = ColorField("Background of your messages in the light theme")
    private val promptDark = ColorField("Background of your messages in the dark theme")
    private val width = ComboBox(SessionWidth.entries.toTypedArray())
    private val pixels = JSpinner(SpinnerNumberModel(WIDTHS_PX.first, WIDTHS_PX.first, WIDTHS_PX.last, 10))
    private val told = wrapped("", { JBUI.Fonts.label() }, UIUtil.getErrorForeground())
    private var problem: String? = null

    /** A colour dialog is open over the editor. */
    var picking = false
        private set

    /** Called when what the editor tells the user changed, and with it the height it needs. */
    var retold: () -> Unit = {}

    val component: JComponent = panel {
        row("Font:") {
            cell(family)
            label("Size:")
            cell(size)
        }
        row("Text color:") {
            label("Light theme")
            cell(textLight)
            label("Dark theme")
            cell(textDark)
        }.rowComment("Empty for the theme's own. Code keeps its font and follows the size.")
        row("Your messages:") {
            cell(style)
            cell(bold)
            cell(markdown)
        }
        row("Their background:") {
            label("Light theme")
            cell(promptLight)
            label("Dark theme")
            cell(promptDark)
        }
        row("Session width:") {
            cell(width)
            cell(pixels)
        }.rowComment("Of the thread, the message field and the requests together; never wider than the tab.")
        row { cell(told).align(com.intellij.ui.dsl.builder.AlignX.FILL) }
        row { button("Reset to Defaults") { problem = null; show(SessionAppearance(), null); changed(value) } }
    }

    init {
        ComboboxSpeedSearch.installOn(family)
        family.addActionListener { choose { copy(fontFamily = family.item.takeIf { it != IDE_FONT }) } }
        size.addChangeListener { choose { copy(fontSize = (size.value as Int).takeIf { it != SessionLooks.ideFont.size }) } }
        style.addActionListener { choose { copy(promptStyle = style.item) } }
        bold.addActionListener { choose { copy(promptBold = bold.isSelected) } }
        markdown.addActionListener { choose { copy(promptMarkdown = markdown.isSelected) } }
        width.addActionListener { choose { copy(width = this@AppearanceEditor.width.item) } }
        pixels.addChangeListener { choose { copy(widthPx = pixels.value as Int) } }
        ApplicationManager.getApplication().executeOnPooledThread {
            val names = pageFonts()
            ApplicationManager.getApplication().invokeLater({ installed = names; sync() }, ModalityState.any())
        }
        sync()
    }

    /** Puts [looks] into the controls; [problem] says why what is saved could not be read. */
    fun show(looks: SessionAppearance, problem: String?) {
        value = looks
        this.problem = problem
        for (field in listOf(textLight, textDark, promptLight, promptDark)) field.forget()
        sync()
    }

    private fun choose(change: SessionAppearance.() -> SessionAppearance) {
        if (syncing) return
        value = value.change()
        problem = null
        sync()
        changed(value)
    }

    private fun sync() {
        syncing = true
        try {
            val chosen = value.fontFamily
            family.model = DefaultComboBoxModel((listOf(IDE_FONT) + (listOfNotNull(chosen) + installed.orEmpty()).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)).toTypedArray())
            family.selectedItem = chosen ?: IDE_FONT
            size.value = (value.fontSize ?: SessionLooks.ideFont.size).coerceIn(FONT_SIZES)
            textLight.show(value.text.light)
            textDark.show(value.text.dark)
            style.selectedItem = value.promptStyle
            bold.isSelected = value.promptBold
            markdown.isSelected = value.promptMarkdown
            promptLight.show(value.promptBackground.light)
            promptDark.show(value.promptBackground.dark)
            val filled = value.promptStyle != PromptStyle.PLAIN
            promptLight.isEnabled = filled
            promptDark.isEnabled = filled
            width.selectedItem = value.width
            pixels.value = value.widthPx
            pixels.isEnabled = value.width == SessionWidth.CUSTOM
        } finally {
            syncing = false
        }
        tell()
    }

    private fun tell() {
        val text = (listOfNotNull(problem?.let { "The saved look cannot be read, so the defaults are shown: $it" }) +
            listOf(textLight, textDark, promptLight, promptDark).mapNotNull { it.mistake } + contrastWarnings(value)).joinToString("\n")
        if (told.text == text) return
        told.text = text
        told.parent?.revalidate()
        retold()
    }

    /** A colour by its swatch, which opens the picker, or as text; empty for the theme's own. */
    private inner class ColorField(private val name: String) : JPanel(BorderLayout(JBUI.scale(4), 0)) {
        private val swatch = object : ColorPanel() {
            // The platform's own picker is drawn inside the IDE's frame, so under a popup's window.
            override fun onPressed() {
                if (!isEnabled) return
                picking = true
                try {
                    val color = ColorChooserService.getInstance().showDialog(this, name, selectedColor, false, listOf(CHOOSING), false) ?: return
                    mark(null)
                    pick(Rgb.of(color))
                } finally {
                    picking = false
                }
            }
        }
        private val field = JBTextField(8).apply { emptyText.text = "Theme's"; accessibleContext.accessibleName = name }

        /** What is wrong with the text, which then changes nothing. */
        var mistake: String? = null
            private set

        init {
            isOpaque = false
            add(swatch, BorderLayout.WEST)
            add(field, BorderLayout.CENTER)
            field.document.addDocumentListener(object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) {
                    if (syncing) return
                    val typed = Rgb.typed(field.text)
                    mark(if (typed == null && field.text.isNotBlank()) "$name: \"${field.text}\" is not a color like #1f2024" else null)
                    if (mistake == null) pick(typed) else tell()
                }
            })
        }

        private fun mark(mistake: String?) {
            this.mistake = mistake
            field.putClientProperty("JComponent.outline", if (mistake == null) null else "error")
        }

        private fun pick(color: Rgb?) = choose {
            when (this@ColorField) {
                textLight -> copy(text = text.copy(light = color))
                textDark -> copy(text = text.copy(dark = color))
                promptLight -> copy(promptBackground = promptBackground.copy(light = color))
                else -> copy(promptBackground = promptBackground.copy(dark = color))
            }
        }

        fun show(color: Rgb?) {
            swatch.selectedColor = color?.color
            // The text being typed is the user's: a field may not be changed from its own listener either.
            if (mistake == null && (Rgb.typed(field.text) != color || color == null && field.text.isNotEmpty())) field.text = color?.hex.orEmpty()
        }

        /** Lets what was typed and is no colour go with the next [show]. */
        fun forget() = mark(null)

        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            swatch.isEnabled = enabled
            field.isEnabled = enabled
        }
    }
}

/** Hears nothing: without a listener the platform's colour dialog copies the colour to the clipboard instead of choosing it. */
private val CHOOSING = object : ColorPickerListener {
    override fun colorChanged(color: Color?) = Unit
    override fun closed(color: Color?) = Unit
}

/** Fonts of Java's own that no other program knows. */
private val LOGICAL = setOf(Font.DIALOG, Font.DIALOG_INPUT, Font.SANS_SERIF, Font.SERIF, Font.MONOSPACED)

/**
 * The fonts both Swing and the page can show. Java also lists those the IDE's runtime brings along, which a browser does
 * not find unless they are installed in Windows as well. Not for the EDT.
 */
private fun pageFonts(): List<String> {
    val brought = Path.of(System.getProperty("java.home"), "lib", "fonts").listDirectoryEntries("*.{ttf,otf}")
        .flatMap { file -> Font.createFonts(file.toFile()).map { it.getFamily(Locale.ROOT) } }.toSet()
    val key = """SOFTWARE\Microsoft\Windows NT\CurrentVersion\Fonts"""
    val inWindows = listOf(WinReg.HKEY_LOCAL_MACHINE, WinReg.HKEY_CURRENT_USER)
        .flatMap { root -> if (Advapi32Util.registryKeyExists(root, key)) Advapi32Util.registryGetValues(root, key).keys else emptySet() }
    return GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames(Locale.ROOT)
        .filter { name -> isFontFamily(name) && name !in LOGICAL && (name !in brought || inWindows.any { it.startsWith(name) }) }
}

/** Opens the look of the session views under the button [anchor], or in the middle of any larger one; every choice shows in all of them at once and is kept. */
fun showAppearancePopup(anchor: Component) {
    val settings = MyAirSettings.getInstance()
    val editor = AppearanceEditor(settings::saveAppearance)
    editor.show(settings.appearance, settings.appearanceProblem)
    val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(8, 12)
        add(editor.component)
    }, null)
        .setTitle("Session View Appearance")
        .setRequestFocus(true)
        .setFocusable(true)
        .setMovable(true)
        .setResizable(true)
        .setCancelOnClickOutside(true)
        .setCancelCallback { !editor.picking }
        .setCancelKeyEnabled(true)
        .createPopup()
    editor.retold = { popup.pack(false, true) }
    if (anchor.height < JBUI.scale(60)) popup.showUnderneathOf(anchor) else popup.showInCenterOf(anchor)
}
