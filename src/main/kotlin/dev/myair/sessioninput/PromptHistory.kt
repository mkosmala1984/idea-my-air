package dev.myair.sessioninput

/** Walks through earlier prompts as a shell does; [prompts] gives them, oldest first, when a walk starts. */
class PromptHistory(private val prompts: () -> List<String>) {
    private var entries = emptyList<String>()
    private var at = 0

    /** The prompt before the one shown. Null when there is none, or when [text] is the user's own, which is not to be replaced. */
    fun earlier(text: String): String? {
        if (text.isEmpty()) {
            entries = prompts().filter { it.isNotBlank() }.fold(ArrayList()) { all, prompt -> all.apply { if (lastOrNull() != prompt) add(prompt) } }
            at = entries.size
        } else if (!shows(text)) return null
        if (at == 0) return null
        return entries[--at]
    }

    /** The prompt after the one shown, empty after the last; null when [text] is none of the history. */
    fun later(text: String): String? {
        if (text.isEmpty() || !shows(text)) return null
        at++
        return entries.getOrElse(at) { "" }
    }

    private fun shows(text: String) = entries.getOrNull(at) == text
}
