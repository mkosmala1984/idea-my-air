package dev.myair.sessioninput

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.awt.Color
import java.util.Locale
import kotlin.math.pow

/** The font sizes offered and stored, in pixels. */
val FONT_SIZES = 8..36

/** The widths in pixels a user may set. */
val WIDTHS_PX = 320..4000

/** What a font family may be called: nothing that could end a quoted name in a style. The page checks the same. */
private val FAMILY = Regex("""[\p{L}\p{N} ._&'()+,-]{1,100}""")
private val HEX = Regex("#[0-9a-f]{6}")

fun isFontFamily(name: String) = FAMILY.matches(name) && name.isNotBlank()

/** An opaque colour, written `#rrggbb`. */
@JvmInline
value class Rgb(val value: Int) {
    init {
        require(value in 0..0xFFFFFF) { "not a colour: $value" }
    }

    val hex: String get() = String.format(Locale.ROOT, "#%06x", value)
    val color: Color get() = Color(value)

    companion object {
        fun of(color: Color) = Rgb(color.rgb and 0xFFFFFF)

        /** Null when [text] is not `#rrggbb`; capitals and a missing `#` are taken. */
        fun typed(text: String): Rgb? = ("#" + text.trim().removePrefix("#").lowercase(Locale.ROOT)).takeIf(HEX::matches)?.let(::parse)

        fun parse(hex: String): Rgb {
            require(HEX.matches(hex)) { "\"$hex\" is not a colour like #1f2024" }
            return Rgb(hex.drop(1).toInt(16))
        }
    }
}

/** A colour for each theme; null is the theme's own. */
data class ThemeColor(val light: Rgb? = null, val dark: Rgb? = null) {
    fun of(dark: Boolean) = if (dark) this.dark else light
}

/** How the user's own messages stand in the thread. */
enum class PromptStyle(val wire: String, private val label: String) {
    BLOCK("block", "Highlighted block"), BUBBLE("bubble", "Bubble on the right"), PLAIN("plain", "Plain text");

    override fun toString() = label
}

/** How wide the session gets; [em] in font sizes, null for one that has no such measure. */
enum class SessionWidth(val wire: String, val em: Float?, private val label: String) {
    NARROW("narrow", 44f, "Narrow"), MEDIUM("medium", 58f, "Medium"), WIDE("wide", 80f, "Wide"), FULL("full", null, "Whole tab"), CUSTOM("custom", null, "Pixels:");

    override fun toString() = label
}

/**
 * How every session view looks. The defaults follow the IDE and its theme. [fontFamily] and [fontSize] are null for the
 * IDE's, [codeFamily] for the one built into the page; [code] is the colour of code within the text; [widthPx] counts with [SessionWidth.CUSTOM] only. No value that breaks a rule can be made.
 */
data class SessionAppearance(
    val fontFamily: String? = null, val fontSize: Int? = null, val text: ThemeColor = ThemeColor(),
    val promptStyle: PromptStyle = PromptStyle.BLOCK, val promptBackground: ThemeColor = ThemeColor(), val promptBold: Boolean = false, val promptMarkdown: Boolean = false,
    val width: SessionWidth = SessionWidth.MEDIUM, val widthPx: Int = 900,
    val codeFamily: String? = null, val code: ThemeColor = ThemeColor(),
    /** Whether text of the thread is copied by being selected. */
    val copySelection: Boolean = true,
    /** Whether the thread tells of claude's tool calls and of its background tasks that ended. */
    val showWork: Boolean = true,
) {
    init {
        for (family in listOfNotNull(fontFamily, codeFamily)) require(isFontFamily(family)) { "\"$family\" is no name of a font" }
        require(fontSize == null || fontSize in FONT_SIZES) { "font size $fontSize is not in $FONT_SIZES" }
        require(widthPx in WIDTHS_PX) { "width $widthPx is not in $WIDTHS_PX" }
    }

    /** The widest the column gets with text of [fontSize] pixels, its margins included; null for the whole tab. */
    fun columnWidth(fontSize: Int): Int? = if (width == SessionWidth.CUSTOM) widthPx else width.em?.let { (fontSize * it).toInt() }

    /** With the size [step] pixels away from [shown], as far as sizes go; back at the IDE's own size, [ide], it follows the IDE again. */
    fun resized(shown: Int, step: Int, ide: Int) = copy(fontSize = (shown + step).coerceIn(FONT_SIZES).takeIf { it != ide })

    /** As JSON with what differs from the defaults only, so that a new setting needs no change of what is stored; null when nothing does. */
    fun stored(): String? {
        val o = JsonObject()
        val default = SessionAppearance()
        if (fontFamily != null) o.addProperty("fontFamily", fontFamily)
        if (fontSize != null) o.addProperty("fontSize", fontSize)
        text.light?.let { o.addProperty("textLight", it.hex) }
        text.dark?.let { o.addProperty("textDark", it.hex) }
        if (codeFamily != null) o.addProperty("codeFamily", codeFamily)
        code.light?.let { o.addProperty("codeLight", it.hex) }
        code.dark?.let { o.addProperty("codeDark", it.hex) }
        if (promptStyle != default.promptStyle) o.addProperty("promptStyle", promptStyle.wire)
        promptBackground.light?.let { o.addProperty("promptLight", it.hex) }
        promptBackground.dark?.let { o.addProperty("promptDark", it.hex) }
        if (promptBold) o.addProperty("promptBold", true)
        if (promptMarkdown) o.addProperty("promptMarkdown", true)
        if (width != default.width) o.addProperty("width", width.wire)
        if (widthPx != default.widthPx) o.addProperty("widthPx", widthPx)
        if (copySelection != default.copySelection) o.addProperty("copySelection", copySelection)
        if (showWork != default.showWork) o.addProperty("showWork", showWork)
        return if (o.isEmpty) null else o.toString()
    }

    companion object {
        /** Reads what [stored] wrote; an unknown name and a value of another kind throw [IllegalArgumentException]. */
        fun parse(stored: String?): SessionAppearance {
            if (stored == null) return SessionAppearance()
            val o = try {
                JsonParser.parseString(stored)
            } catch (e: JsonParseException) {
                throw IllegalArgumentException("not JSON: ${e.message}", e)
            }
            require(o is JsonObject) { "not a JSON object: $stored" }
            val left = o.keySet().toMutableSet()
            fun <T> read(name: String, take: (JsonElement) -> T?): T? {
                if (!left.remove(name)) return null
                return requireNotNull(take(o[name])) { "$name cannot be ${o[name]}" }
            }
            fun string(name: String) = read(name) { e -> e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
            fun flag(name: String) = read(name) { e -> e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean }
            fun int(name: String) = read(name) { e -> e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull() }
            fun color(name: String) = string(name)?.let(Rgb::parse)
            val default = SessionAppearance()
            val read = SessionAppearance(
                string("fontFamily"), int("fontSize"), ThemeColor(color("textLight"), color("textDark")),
                string("promptStyle")?.let { wire -> requireNotNull(PromptStyle.entries.find { it.wire == wire }) { "unknown promptStyle \"$wire\"" } } ?: default.promptStyle,
                ThemeColor(color("promptLight"), color("promptDark")), flag("promptBold") ?: default.promptBold, flag("promptMarkdown") ?: default.promptMarkdown,
                string("width")?.let { wire -> requireNotNull(SessionWidth.entries.find { it.wire == wire }) { "unknown width \"$wire\"" } } ?: default.width,
                int("widthPx") ?: default.widthPx,
                string("codeFamily"), ThemeColor(color("codeLight"), color("codeDark")),
                flag("copySelection") ?: default.copySelection, flag("showWork") ?: default.showWork,
            )
            require(left.isEmpty()) { "unknown ${left.joinToString()}" }
            return read
        }
    }
}

/** The page's own colours (`session.css`), by which a contrast is judged where the user set none. */
private class Ground(val name: String, val dark: Boolean, val text: Rgb, val page: Rgb, val prompt: Rgb, val code: Rgb, val codeGround: Rgb)

private val GROUNDS = listOf(
    Ground("light", false, Rgb(0x1F2024), Rgb(0xFFFFFF), Rgb(0xEDF3FF), Rgb(0x3E5270), Rgb(0xF2F3F5)),
    Ground("dark", true, Rgb(0xDFE1E5), Rgb(0x1E1F22), Rgb(0x25324D), Rgb(0xB3C5E0), Rgb(0x2B2D30)),
)

/** What WCAG asks of text of an ordinary size. */
const val ENOUGH_CONTRAST = 4.5

/** The contrast ratio of two colours, from 1 to 21. */
fun contrast(a: Rgb, b: Rgb): Double {
    fun luminance(c: Rgb): Double {
        val (r, g, blue) = listOf(16, 8, 0).map { shift ->
            val part = (c.value shr shift and 0xFF) / 255.0
            if (part <= 0.04045) part / 12.92 else ((part + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * r + 0.7152 * g + 0.0722 * blue
    }
    val (low, high) = listOf(luminance(a), luminance(b)).sorted()
    return (high + 0.05) / (low + 0.05)
}

/** What is hard to read with the colours the user chose, one line each; the choice stands all the same. */
fun contrastWarnings(looks: SessionAppearance): List<String> = GROUNDS.flatMap { ground ->
    val text = looks.text.of(ground.dark) ?: ground.text
    val prompt = if (looks.promptStyle == PromptStyle.PLAIN) null else looks.promptBackground.of(ground.dark) ?: ground.prompt
    fun warning(what: String, on: Rgb, color: Rgb = text) = contrast(color, on).takeIf { it < ENOUGH_CONTRAST }?.let {
        // Rounded down: 4.46 is not enough and must not read as 4.5.
        "$what in the ${ground.name} theme is hard to read: contrast ${String.format(Locale.ROOT, "%.1f", kotlin.math.floor(it * 10) / 10)}:1, below $ENOUGH_CONTRAST:1"
    }
    listOfNotNull(warning("Text", ground.page), warning("Code", ground.codeGround, looks.code.of(ground.dark) ?: ground.code), prompt?.let { warning("Your messages' text", it) })
}
