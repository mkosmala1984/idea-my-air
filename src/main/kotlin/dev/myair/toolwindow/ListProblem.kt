package dev.myair.toolwindow

import java.nio.file.Path

/**
 * What the panel says above its lists while they are not what is on disk: the [refreshError] of the last refresh ([loaded]:
 * an earlier one worked, and the lists still show it), else the [broken] transcripts with why; null when all was read.
 */
fun listProblem(loaded: Boolean, refreshError: String?, broken: Map<Path, String>): String? = when {
    refreshError != null && loaded -> "The sessions are not up to date, as they cannot be read now. $refreshError"
    refreshError != null -> "The sessions cannot be read. $refreshError"
    broken.isEmpty() -> null
    else -> {
        val (file, error) = broken.entries.first()
        (if (broken.size == 1) "A transcript cannot be read, so its session is missing or not up to date."
        else "${broken.size} transcripts cannot be read, so their sessions are missing or not up to date. The first one:") + " $file: $error"
    }
}
