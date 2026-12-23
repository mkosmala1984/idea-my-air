package dev.myair.store

/**
 * Takes why one file of many could not be read, so that the others still are: any of them may be damaged, as a power loss
 * leaves it. A reader without one fails on the first problem ([failOnProblem]).
 */
typealias OnProblem = (problem: String, cause: Throwable) -> Unit

fun failOnProblem(problem: String, cause: Throwable): Nothing = throw IllegalStateException(problem, cause)
