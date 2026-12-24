package dev.myair.sessioninput

import dev.myair.sessionview.Question

/** The answers being given to [questions]: chosen options, an answer in the user's own words, or for a multiple choice both. */
class QuestionAnswers(val questions: List<Question>) {
    private val chosen = questions.map { LinkedHashSet<Int>() }
    private val own = questions.map { "" }.toMutableList()

    /** The question the number keys choose in. */
    var active = 0
        private set

    val complete: Boolean get() = questions.indices.all(::answered)

    fun answered(question: Int) = chosen[question].isNotEmpty() || own[question].isNotBlank()

    fun isChosen(question: Int, option: Int) = option in chosen[question]

    fun ownAnswer(question: Int) = own[question]

    fun activate(question: Int) {
        require(question in questions.indices) { "no question $question" }
        active = question
    }

    /** Chooses an option, or takes it back in a multiple choice. A single choice replaces the answer before it. */
    fun choose(question: Int, option: Int) {
        require(option in questions[question].options.indices) { "no option $option in ${questions[question]}" }
        val choice = chosen[question]
        if (questions[question].multiSelect) {
            if (!choice.remove(option)) choice += option
        } else {
            choice.clear()
            choice += option
            own[question] = ""
        }
    }

    fun answerOwn(question: Int, text: String) {
        own[question] = text
        if (text.isNotBlank() && !questions[question].multiSelect) chosen[question].clear()
    }

    /** Makes the next question without an answer the active one; false when every one has it. */
    fun advance(): Boolean {
        val next = (active + 1 until questions.size).firstOrNull { !answered(it) } ?: questions.indices.firstOrNull { !answered(it) } ?: return false
        active = next
        return true
    }

    /** By the question's text; several choices joined by a comma, as claude's own terminal does. */
    fun answers(): Map<String, String> {
        check(complete) { "a question has no answer yet" }
        return questions.withIndex().associate { (i, question) ->
            question.text to (chosen[i].sorted().map { question.options[it].label } + own[i].trim()).filter { it.isNotEmpty() }.joinToString(", ")
        }
    }
}
