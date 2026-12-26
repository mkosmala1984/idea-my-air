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
import java.awt.font.FontRenderContext
import java.nio.file.Path
import java.util.Locale
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.event.DocumentEvent
import kotlin.io.path.listDirectoryEntries

/** Stands for the font a session has when none is chosen, in both lists. */
private const val DEFAULT_FONT = ""

/** The controls for a [SessionAppearance]. [changed] gets every choice of the user's at once, and nothing [show] puts there. */
internal class AppearanceEditor(private val changed: (SessionAppearance) -> Unit) {
    var value = SessionAppearance()
        private set
    private var syncing = false

    /** Null until they are read. */
    private var installed: PageFonts? = null
    private val family = fontList("Font", "The IDE's font")
    private val codeFamily = fontList("Code font", "JetBrains Mono (built in)")
    private val size = JSpinner(SpinnerNumberModel(FONT_SIZES.first, FONT_SIZES.first, FONT_SIZES.last, 1))
    private val textLight = ColorField("Text color in the light theme")
    private val textDark = ColorField("Text color in the dark theme")
    private val codeLight = ColorField("Code color in the light theme")
    private val codeDark = ColorField("Code color in the dark theme")
    private val style = ComboBox(PromptStyle.entries.toTypedArray())
    private val bold = JBCheckBox("Bold")
    private val markdown = JBCheckBox("Formatted as Markdown")
    private val promptLight = ColorField("Background of your messages in the light theme")
    private val promptDark = ColorField("Background of your messages in the dark theme")
    private val colors = listOf(textLight, textDark, codeLight, codeDark, promptLight, promptDark)
    private val width = ComboBox(SessionWidth.entries.toTypedArray())
    private val pixels = JSpinner(SpinnerNumberModel(WIDTHS_PX.first, WIDTHS_PX.first, WIDTHS_PX.last, 10))
    /** Named as the terminal's own setting. */
    private val copySelection = JBCheckBox("Copy to clipboard on selection")
    private val showWork = JBCheckBox("Show Claude's work")
    private val told = note("", color = UIUtil.getErrorForeground())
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
        }.rowComment("Empty for the theme's own.")
        row("Code font:") { cell(codeFamily) }.rowComment("Its size follows the text's.")
        row("Code color:") {
            label("Light theme")
            cell(codeLight)
            label("Dark theme")
            cell(codeDark)
        }.rowComment("Of code within the text; blocks and diffs keep the colors of their syntax.")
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
        row { cell(showWork) }.rowComment("Commands, other tool calls and background tasks that finished. Edits, and errors that end a turn, always show.")
        row { cell(copySelection) }.rowComment("Text selected in the thread, not in the message field.")
        row { cell(told).align(com.intellij.ui.dsl.builder.AlignX.FILL) }
        row { button("Reset to Defaults") { problem = null; show(SessionAppearance(), null); changed(value) } }
    }

    init {
        family.addActionListener { choose { copy(fontFamily = family.item.takeIf { it != DEFAULT_FONT }) } }
        codeFamily.addActionListener { choose { copy(codeFamily = this@AppearanceEditor.codeFamily.item.takeIf { it != DEFAULT_FONT }) } }
        size.addChangeListener { choose { copy(fontSize = (size.value as Int).takeIf { it != SessionLooks.ideFont.size }) } }
        style.addActionListener { choose { copy(promptStyle = style.item) } }
        bold.addActionListener { choose { copy(promptBold = bold.isSelected) } }
        markdown.addActionListener { choose { copy(promptMarkdown = markdown.isSelected) } }
        width.addActionListener { choose { copy(width = this@AppearanceEditor.width.item) } }
        copySelection.addActionListener { choose { copy(copySelection = this@AppearanceEditor.copySelection.isSelected) } }
        showWork.addActionListener { choose { copy(showWork = this@AppearanceEditor.showWork.isSelected) } }
        pixels.addChangeListener { choose { copy(widthPx = pixels.value as Int) } }
        ApplicationManager.getApplication().executeOnPooledThread {
            val fonts = pageFonts()
            ApplicationManager.getApplication().invokeLater({ installed = fonts; sync() }, ModalityState.any())
        }
        sync()
    }

    /** Puts [looks] into the controls; [problem] says why what is saved could not be read. */
    fun show(looks: SessionAppearance, problem: String?) {
        value = looks
        this.problem = problem
        for (field in colors) field.forget()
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
            family.offer(value.fontFamily, installed?.all.orEmpty())
            codeFamily.offer(value.codeFamily, installed?.monospaced.orEmpty())
            size.value = (value.fontSize ?: SessionLooks.ideFont.size).coerceIn(FONT_SIZES)
            textLight.show(value.text.light)
            textDark.show(value.text.dark)
            codeLight.show(value.code.light)
            codeDark.show(value.code.dark)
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
            copySelection.isSelected = value.copySelection
            showWork.isSelected = value.showWork
            pixels.isEnabled = value.width == SessionWidth.CUSTOM
        } finally {
            syncing = false
        }
        tell()
    }

    /** A list of fonts whose first entry, [default], is that of a session where none is chosen. */
    private fun fontList(name: String, default: String) = ComboBox(DefaultComboBoxModel(arrayOf(DEFAULT_FONT))).apply {
        renderer = SimpleListCellRenderer.create("") { font -> if (font == DEFAULT_FONT) default else if (installed?.all?.contains(font) == false) "$font (not installed)" else font }
        accessibleContext.accessibleName = name
        ComboboxSpeedSearch.installOn(this)
    }

    private fun ComboBox<String>.offer(chosen: String?, fonts: List<String>) {
        model = DefaultComboBoxModel((listOf(DEFAULT_FONT) + (listOfNotNull(chosen) + fonts).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)).toTypedArray())
        selectedItem = chosen ?: DEFAULT_FONT
    }

    private fun tell() {
        val text = (listOfNotNull(problem?.let { "The saved look cannot be read, so the defaults are shown: $it" }) +
            colors.mapNotNull { it.mistake } + contrastWarnings(value)).joinToString("\n")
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
                codeLight -> copy(code = code.copy(light = color))
                codeDark -> copy(code = code.copy(dark = color))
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

private class PageFonts(val all: List<String>, val monospaced: List<String>)

/**
 * The fonts both Swing and the page can show. Java also lists those the IDE's runtime brings along, which a browser does
 * not find unless they are installed in Windows as well. Not for the EDT.
 */
private fun pageFonts(): PageFonts {
    val brought = Path.of(System.getProperty("java.home"), "lib", "fonts").listDirectoryEntries("*.{ttf,otf}")
        .flatMap { file -> Font.createFonts(file.toFile()).map { it.getFamily(Locale.ROOT) } }.toSet()
    val key = """SOFTWARE\Microsoft\Windows NT\CurrentVersion\Fonts"""
    val inWindows = listOf(WinReg.HKEY_LOCAL_MACHINE, WinReg.HKEY_CURRENT_USER)
        .flatMap { root -> if (Advapi32Util.registryKeyExists(root, key)) Advapi32Util.registryGetValues(root, key).keys else emptySet() }
    val all = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames(Locale.ROOT)
        .filter { name -> isFontFamily(name) && name !in LOGICAL && (name !in brought || inWindows.any { it.startsWith(name) }) }
    val context = FontRenderContext(null, true, true)
    val monospaced = all.filter { name ->
        val font = Font(name, Font.PLAIN, 100)
        font.canDisplayUpTo("iWm0") < 0 && "iWm0".map { font.getStringBounds(it.toString(), context).width }.distinct().size == 1
    }
    return PageFonts(all, monospaced)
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
