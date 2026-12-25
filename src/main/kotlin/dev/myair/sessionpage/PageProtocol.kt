package dev.myair.sessionpage

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.sessioninput.SessionAppearance
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.isRegularFile

// The plugin's side of `session-web/src/protocol.json` (SessionPageProtocolTest); `sessionview/Turn.kt` writes the thread's messages.

/** A message the session page posts through `window.mySessionPost`. */
sealed interface PageRequest {
    /** The page is up and shows what it is given from now on. */
    data object Ready : PageRequest
    data class OpenUrl(val url: String) : PageRequest

    /** [path] as a tool or an answer names it: absolute, or relative to the session's directory. [line] counts from 1. */
    data class OpenFile(val path: String, val line: Int?) : PageRequest

    /** The edit made by tool [item] of [turn]. */
    data class OpenDiff(val turn: String, val item: String) : PageRequest

    /** What [turn] did to the file it changed at [path], as the turn's list names it, or to all of them. */
    data class OpenTurnDiff(val turn: String, val path: String?) : PageRequest

    /** Image [index], from 0, of the result of tool [item] in [turn], or, without one, of the message that started it. */
    data class OpenImage(val turn: String, val item: String?, val index: Int) : PageRequest
    data class Copy(val text: String) : PageRequest

    /** An enlarged diagram covers the page, or no longer does. */
    data class Enlarged(val open: Boolean) : PageRequest

    /** The search over the thread opened, and takes the keyboard, or closed. */
    data class Finding(val open: Boolean) : PageRequest

    /** The list of the user's messages opened, and takes the keyboard, or closed; with [back] the keyboard goes back to where it was. */
    data class Outlining(val open: Boolean, val back: Boolean) : PageRequest

    /** The search or the list of messages went to another place of the thread. */
    data object Jumped : PageRequest

    /** Escape was pressed in the page and nothing there took it. */
    data object Interrupt : PageRequest

    /** Go back to before the message of [turn]. */
    data class Rewind(val turn: String) : PageRequest

    /** Begin a session from the message of [turn]; [x] and [y] are where it was asked, in the page. */
    data class NewSession(val turn: String, val x: Int, val y: Int) : PageRequest

    /** The menu of the message of [turn], at [x] and [y] in the page. */
    data class PromptMenu(val turn: String, val x: Int, val y: Int) : PageRequest
    data class ScriptError(val message: String) : PageRequest

    /** An error left the page without the thread; only a new page shows it again. */
    data class Ended(val message: String) : PageRequest

    companion object {
        /** Parses a posted message; an unknown type, and a field missing, of another type or not in the contract, throws. */
        fun parse(json: String): PageRequest {
            val o = JsonParser.parseString(json).asJsonObject
            fun string(name: String): String = o[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                ?: throw IllegalArgumentException("session page message without $name: $json")
            fun fields(vararg names: String) = require(o.keySet() == names.toSet() + "type") { "session page message with other fields than ${names.toList()}: $json" }
            fun number(name: String): Int = o[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble?.toInt()
                ?: throw IllegalArgumentException("session page message without the number $name: $json")
            fun flag(name: String): Boolean {
                val flag = o[name]
                require(flag != null && flag.isJsonPrimitive && flag.asJsonPrimitive.isBoolean) { "session page message with a bad $name: $json" }
                return flag.asBoolean
            }
            return when (val type = string("type")) {
                "ready" -> Ready.also { fields() }
                "openUrl" -> fields("url").let { OpenUrl(string("url")) }
                "openFile" -> {
                    fields("path", "line")
                    val line = o["line"].takeUnless { it.isJsonNull }
                    require(line == null || line.isJsonPrimitive && line.asJsonPrimitive.isNumber) { "session page message with a bad line: $json" }
                    OpenFile(string("path"), line?.asInt)
                }
                "openDiff" -> fields("turn", "item").let { OpenDiff(string("turn"), string("item")) }
                "openTurnDiff" -> fields("turn", "path").let { OpenTurnDiff(string("turn"), if (o["path"].isJsonNull) null else string("path")) }
                "openImage" -> {
                    fields("turn", "item", "index")
                    val index = o["index"].takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()
                    OpenImage(string("turn"), if (o["item"].isJsonNull) null else string("item"), requireNotNull(index) { "session page message with a bad index: $json" })
                }
                "copy" -> fields("text").let { Copy(string("text")) }
                "enlarged" -> fields("open").let { Enlarged(flag("open")) }
                "finding" -> fields("open").let { Finding(flag("open")) }
                "jumped" -> Jumped.also { fields() }
                "outlining" -> fields("open", "back").let { Outlining(flag("open"), flag("back")) }
                "interrupt" -> Interrupt.also { fields() }
                "rewind" -> fields("turn").let { Rewind(string("turn")) }
                "newSession" -> fields("turn", "x", "y").let { NewSession(string("turn"), number("x"), number("y")) }
                "promptMenu" -> fields("turn", "x", "y").let { PromptMenu(string("turn"), number("x"), number("y")) }
                "scriptError" -> fields("message").let { ScriptError(string("message")) }
                "ended" -> fields("message").let { Ended(string("message")) }
                else -> throw IllegalArgumentException("unknown session page message type $type: $json")
            }
        }
    }
}

/** The script that gives the page [messages] in order; each goes in as a string literal. */
fun applyScript(messages: List<JsonObject>): String {
    val gson = Gson()
    // Gson escapes the line separators and `<` that would end a literal or a script.
    return messages.joinToString("\n") { "window.mySession.apply(${gson.toJson(it.toString())});" }
}

/** The `look` the page gets with a thread and a theme: [looks] with text of [fontSize] pixels, in the colours of one theme. */
fun pageLook(looks: SessionAppearance, dark: Boolean, fontSize: Int) = JsonObject().apply {
    addProperty("fontFamily", looks.fontFamily)
    addProperty("fontSize", fontSize)
    addProperty("textColor", looks.text.of(dark)?.hex)
    addProperty("codeFamily", looks.codeFamily)
    addProperty("codeColor", looks.code.of(dark)?.hex)
    addProperty("promptStyle", looks.promptStyle.wire)
    addProperty("promptColor", looks.promptBackground.of(dark)?.hex)
    addProperty("promptBold", looks.promptBold)
    addProperty("promptMarkdown", looks.promptMarkdown)
    addProperty("width", looks.columnWidth(fontSize))
    addProperty("copySelection", looks.copySelection)
    addProperty("showWork", looks.showWork)
}

fun themeMessage(dark: Boolean, look: JsonObject) = JsonObject().apply {
    addProperty("type", "theme")
    addProperty("dark", dark)
    add("look", look)
}

fun closeEnlargedMessage() = JsonObject().apply { addProperty("type", "closeEnlarged") }

/** The script run once the page has loaded; [postBody] is the JBCefJSQuery's injection for the argument `json`. */
fun connectScript(postBody: String): String = "window.mySessionPost = function(json) { $postBody };"

/** Whether [url], which Claude may have written, goes to the browser: http and https with a host only. */
fun isWebUrl(url: String): Boolean {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return false
    }
    return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrEmpty()
}

/**
 * The file [path] names, seen from the session's directory [dir]; null when there is none. A path on another machine than
 * [dir]'s is not even looked at: asking for it would sign the user in to a server Claude's answer names.
 */
fun sessionFile(path: String, dir: Path): Path? {
    val target = try {
        dir.resolve(path).normalize()
    } catch (_: InvalidPathException) {
        return null
    }
    val remote = target.root?.toString()?.startsWith("\\\\") == true
    if (remote && target.root != dir.root) return null
    return target.takeIf { it.isRegularFile() }
}
