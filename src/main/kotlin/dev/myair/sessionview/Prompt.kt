package dev.myair.sessionview

import java.time.Instant

/** The part of a prompt's text from [from] to before [to] that was pasted, not typed. */
data class Paste(val from: Int, val to: Int)

/** A message of the user's. claude's marks around what was pasted are not in [text]; [pastes] say where it is, in order. */
data class Prompt(val text: String, val images: List<PromptImage>, val time: Instant, val pastes: List<Paste> = emptyList()) {
    /** This and [next], read by claude as one message. */
    operator fun plus(next: Prompt): Prompt {
        val at = text.length + 1
        return Prompt("$text\n${next.text}", images + next.images, time, pastes + next.pastes.map { Paste(it.from + at, it.to + at) })
    }

    companion object {
        private val OPENING = Regex("<pasted_content id=\"([^\"\\s]+)\">\\n?")

        /**
         * A prompt as claude writes it: its terminal and desktop app put a paste between `<pasted_content id="1a2b">` and
         * `</pasted_content id="1a2b">`, on lines of their own. Words that look like one of them without its pair stay.
         */
        fun of(marked: String, images: List<PromptImage>, time: Instant): Prompt {
            val text = StringBuilder()
            val pastes = ArrayList<Paste>()
            var at = 0
            while (true) {
                val opening = OPENING.find(marked, at) ?: break
                val closing = "</pasted_content id=\"${opening.groupValues[1]}\">"
                val start = opening.range.last + 1
                val end = marked.indexOf(closing, start)
                if (end < 0) {
                    text.append(marked, at, start)
                    at = start
                    continue
                }
                text.append(marked, at, opening.range.first)
                val pasted = marked.substring(start, end).removeSuffix("\n")
                pastes += Paste(text.length, text.length + pasted.length)
                text.append(pasted)
                at = end + closing.length
            }
            return Prompt(text.append(marked, at, marked.length).toString(), images, time, pastes)
        }
    }
}
