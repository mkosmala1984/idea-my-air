package dev.myair.sessionview

private val SETUP = Regex("""^(cd|pushd|popd|export|set|unset|source|\.|sleep|echo|mkdir|Set-Location|Push-Location)(\s|$)|^#|^\${'$'}env:""")
private val ASSIGNMENT = Regex("""^[A-Za-z_]\w*=(?:"[^"]*"|'[^']*'|\$\([^)]*\)|[^\s"'$])*(?:\s+|$)""")
private val WRAPPER = Regex("""^(?:env(?:\s+-u\s+\S+|\s+-[i0])*|nohup|time|timeout(?:\s+-\S+)*\s+\d+[smh]?|\()(?:\s+|(?<=\())""")
/** What stands before the `>` or `<` of a redirection, and not of an arrow. */
private val REDIRECTED = Regex("""\s[\d&]?$""")

/**
 * What a command of a shell does in short: its first part that is not there to set things up (`cd`, variables, `env`),
 * without redirections. Null when that is all of [command], as with a task that is named in words, or when no part is.
 */
internal fun shortCommand(command: String): String? {
    for (part in shellParts(command)) {
        var left = part.trim()
        while (true) left = (ASSIGNMENT.find(left) ?: WRAPPER.find(left) ?: break).let { left.substring(it.range.last + 1) }
        left = left.trim()
        // The end of a `(cd a && b)`.
        if (left.endsWith(")") && left.count { it == ')' } > left.count { it == '(' }) left = left.dropLast(1).trim()
        if (left.isNotEmpty() && !SETUP.containsMatchIn(left)) return left.takeIf { it != command.trim() }
    }
    return null
}

/** [command] without redirections, cut at line ends, `;`, `|`, `&&` and `||`, all outside quotes and `$(...)`; whole when a quote stays open, as an apostrophe does in words. */
private fun shellParts(command: String): List<String> {
    val parts = ArrayList<String>()
    var quote: Char? = null
    var depth = 0
    var from = 0
    var redirected: Int? = null
    fun part(to: Int) = command.substring(from, redirected ?: to)
    var i = 0
    while (i < command.length) {
        val c = command[i]
        when {
            c == '\\' && quote != '\'' && command.getOrNull(i + 1).let { it != null && it in "\"'`$;|&\n" } -> i++
            quote != null -> if (c == quote) quote = null
            c == '"' || c == '\'' -> quote = c
            c == '$' && command.getOrNull(i + 1) == '(' -> { depth++; i++ }
            c == ')' && depth > 0 -> depth--
            depth == 0 && (c == '\n' || c == ';' || c == '|' || c == '&' && command.getOrNull(i + 1) == '&') -> {
                parts += part(i)
                redirected = null
                if (c in "&|" && command.getOrNull(i + 1) == c) i++
                from = i + 1
            }
            depth == 0 && redirected == null && (c == '>' || c == '<') ->
                REDIRECTED.find(command.substring(from, i))?.let { redirected = from + it.range.first }
        }
        i++
    }
    return if (quote != null && parts.isEmpty()) listOf(command) else parts + part(command.length)
}
