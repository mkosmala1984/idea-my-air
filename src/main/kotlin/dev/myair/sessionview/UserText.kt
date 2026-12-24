package dev.myair.sessionview

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** What the text of a `user` line (or of a `system` / `local_command` one) of a transcript or a stream stands for. */
internal sealed interface UserText {
    data class Typed(val text: String) : UserText

    /** What a command printed that claude ran by itself, without the model. */
    data class Output(val text: String) : UserText
    data object Interrupted : UserText

    /** Written by the harness for the model. */
    data object Injected : UserText

    companion object {
        private const val INTERRUPTED = "[Request interrupted by user"
        private val LEADING_CONTEXT = Regex("^(?:\\s*<(system-reminder|ide_\\w+)>[\\s\\S]*?</\\1>)+\\s*")
        private val ANSI = Regex("\u001B\\[[0-9;?]*[A-Za-z]")

        fun of(text: String): UserText = when {
            text.startsWith(INTERRUPTED) -> Interrupted
            text.startsWith("<command-name>") || text.startsWith("<command-message>") -> {
                val name = checkNotNull(tag(text, "command-name")) { "command without a name: ${text.take(200)}" }.trim()
                Typed("/${name.removePrefix("/")} ${tag(text, "command-args").orEmpty()}".trim())
            }
            text.startsWith("<bash-input>") -> Typed("! ${tag(text, "bash-input").orEmpty().trim()}")
            text.startsWith("<local-command-stdout>") || text.startsWith("<local-command-stderr>") || text.startsWith("<bash-stdout>") -> Output(
                listOf("local-command-stdout", "local-command-stderr", "bash-stdout", "bash-stderr")
                    .mapNotNull { tag(text, it)?.trim()?.ifEmpty { null } }.joinToString("\n").replace(ANSI, ""),
            )
            text.startsWith("<task-notification>") || text.startsWith("<local-command-caveat>") -> Injected
            else -> text.replace(LEADING_CONTEXT, "").trim().let { if (it.isEmpty()) Injected else Typed(it) }
        }

        /** [of] the text blocks of a message's `content`; a message of images alone is typed, one without either is null. */
        fun ofMessage(line: JsonObject): UserText? = ofContent(checkNotNull(line.obj("message")?.get("content")) { "no content in ${line.toString().take(300)}" })

        fun ofContent(content: JsonElement): UserText? {
            if (content.isJsonPrimitive) return of(content.asString)
            val blocks = content.asJsonArray.map { it.asJsonObject }
            val texts = blocks.filter { it.string("type") == "text" }.map { of(it.required("text")) }
            texts.firstOrNull { it is Interrupted || it is Output }?.let { return it }
            val typed = texts.filterIsInstance<Typed>().joinToString("\n") { it.text }
            return when {
                typed.isNotEmpty() || imageCount(content) > 0 -> Typed(typed)
                texts.isNotEmpty() -> Injected
                else -> null
            }
        }

        fun imageCount(content: JsonElement): Int =
            if (content.isJsonArray) content.asJsonArray.count { it.asJsonObject.string("type") == "image" } else 0

        private fun tag(text: String, name: String) = Regex("<$name>([\\s\\S]*?)</$name>").find(text)?.groupValues?.get(1)
    }
}
