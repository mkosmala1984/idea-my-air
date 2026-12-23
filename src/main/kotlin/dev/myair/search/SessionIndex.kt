package dev.myair.search

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import dev.myair.claude.queryWords
import dev.myair.store.OnProblem
import dev.myair.store.failOnProblem
import org.sqlite.JDBC
import org.sqlite.SQLiteConfig
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.sql.Connection
import java.text.Normalizer
import java.util.Locale
import kotlin.io.path.createDirectories

/**
 * Full-text index of what the human and the agent said, one row per message, in an SQLite FTS5 table [file] shared by every IDE
 * running this plugin. Transcripts are append-only, so an update reads only the complete lines after the offset stored for
 * each file; a file shorter than that offset has been rewritten and is read again. Tool calls, tool results and thinking are
 * not indexed: they are most of a transcript and hold no conversation.
 *
 * The trigram tokenizer finds any fragment of three or more characters (identifiers, paths) ignoring case, accents and `ł`.
 * Queries with at least one word of three or more characters also filter by any shorter words; a multi-word query of only
 * short words matches as a phrase when it is at least three characters long (such as `pr 42`), while a single word shorter
 * than three characters matches nothing to avoid full-table scans.
 *
 * A line or transcript that cannot be read is left out and told to [onProblem], so the transcripts after it are still indexed.
 */
class SessionIndex(private val file: Path, private val onProblem: OnProblem = ::failOnProblem) {
    init {
        file.parent.createDirectories()
        connect { c ->
            // busy_timeout is active from CONFIG before switching journal_mode; WAL persists in the database header.
            if (!c.pragmaString("PRAGMA journal_mode").equals("wal", ignoreCase = true)) c.execute("PRAGMA journal_mode = WAL")
            // Check version outside a write transaction so opening an already-current index never takes a write lock.
            if (c.scalar("PRAGMA user_version") == FORMAT) return@connect
            c.transaction {
                // Another extraction of text than the one that wrote the rows makes them wrong: start over, as the scanner's cache does.
                if (c.scalar("PRAGMA user_version") != FORMAT) {
                    c.execute("DROP TABLE IF EXISTS msg")
                    c.execute("DROP TABLE IF EXISTS progress")
                    c.execute("CREATE TABLE progress(file TEXT PRIMARY KEY, offset INTEGER NOT NULL)")
                    c.execute("CREATE VIRTUAL TABLE msg USING fts5(folded, text UNINDEXED, file UNINDEXED, tokenize='trigram remove_diacritics 1')")
                    c.execute("PRAGMA user_version = $FORMAT")
                }
            }
        }
    }

    /**
     * Brings the index to the end of every transcript of [files] and forgets the files not among them; returns whether
     * anything changed.
     */
    fun update(files: Collection<Path>): Boolean {
        val wanted = files.associateBy { it.toString() }
        return connect { c ->
            // Looked at without a write lock, so an update with nothing to do never blocks another IDE's.
            val done = c.progress()
            val removed = (done.keys - wanted.keys).toList()
            val toRead = wanted.entries.mapNotNull { (path, transcript) ->
                val size = try { Files.size(transcript) } catch (_: NoSuchFileException) { return@mapNotNull null }
                val prev = done[path]
                if (prev == size) null else Triple(path, transcript, prev)
            }
            if (removed.isEmpty() && toRead.isEmpty()) return@connect false
            var changed = false
            if (removed.isNotEmpty()) {
                c.transaction {
                    for (path in removed) {
                        if (c.offsetOf(path) != null) {
                            c.forget(path)
                            changed = true
                        }
                    }
                }
            }
            // Parse new lines outside the write transaction so the SQLite lock is only held for fast batch inserts.
            for (chunk in toRead.chunked(BATCH_FILES)) {
                var pending = chunk
                var attempt = 0
                while (pending.isNotEmpty()) {
                    val deltas = pending.mapNotNull { (path, transcript, prev) -> readDelta(path, transcript, prev) }
                    if (deltas.isEmpty()) break
                    val retries = ArrayList<Triple<String, Path, Long?>>()
                    val allowInlineRead = attempt >= MAX_CONFLICT_RETRIES
                    c.transaction {
                        for (delta in deltas) {
                            when (val outcome = applyDelta(c, delta, allowInlineRead)) {
                                is ApplyOutcome.Applied -> changed = outcome.changed || changed
                                is ApplyOutcome.Retry -> retries += Triple(delta.path, delta.transcript, outcome.currentDone)
                            }
                        }
                    }
                    pending = retries
                    attempt++
                }
            }
            changed
        }
    }

    /**
     * The transcripts holding a message that contains every word of [query] (any fragment, ignoring case, accents and `ł`),
     * each with the best matching message's text around the match, best match first. Needs at least one word of three or
     * more characters, or a multi-word phrase of at least three characters, so the trigram index can narrow the scan.
     */
    fun search(query: String): Map<Path, String> {
        val words = queryWords(query)
        require(words.isNotEmpty()) { "empty query" }
        val (longWords, shortWords) = words.partition { it.codePointCount(0, it.length) >= 3 }
        val match = if (longWords.isNotEmpty()) {
            longWords.joinToString(" AND ") { "\"${foldStroke(it).replace("\"", "\"\"")}\"" }
        } else {
            val phrase = words.joinToString(" ")
            if (phrase.codePointCount(0, phrase.length) < 3) return emptyMap()
            "\"${foldStroke(phrase).replace("\"", "\"\"")}\""
        }
        val shortFolded = if (longWords.isNotEmpty()) shortWords.map(::foldForMatch) else emptyList()
        val hits = LinkedHashMap<Path, String>()
        connect { c ->
            c.prepareStatement("SELECT file, text, snippet(msg, 0, '', '', '…', 64) FROM msg WHERE folded MATCH ? ORDER BY rank").use { statement ->
                statement.setString(1, match)
                statement.executeQuery().use { rows ->
                    while (rows.next()) {
                        val path = Path.of(rows.getString(1))
                        if (path in hits) continue
                        val text = rows.getString(2)
                        if (shortFolded.isNotEmpty()) {
                            val normalized = foldForMatch(text)
                            if (shortFolded.any { it !in normalized }) continue
                        }
                        val rawSnippet = rows.getString(3)
                        val display = restoreStroke(text, rawSnippet)
                        hits[path] = display.replace(WHITESPACE, " ").trim()
                    }
                }
            }
        }
        return hits
    }

    private data class Delta(
        val path: String, val transcript: Path, val expectedPrev: Long?, val rewritten: Boolean, val end: Long, val messages: List<String>,
    )

    /** Reads and parses lines appended since [prev] (or from 0 if rewritten); null if the file disappeared or cannot be read. */
    private fun readDelta(path: String, transcript: Path, prev: Long?): Delta? = try {
        val size = Files.size(transcript)
        if (prev == size) null else {
            val rewritten = prev != null && (size < prev || !ClaudeSessionScanner.endsLine(transcript, prev))
            val messages = ArrayList<String>()
            val end = ClaudeSessionScanner.forEachCompleteLine(transcript, if (rewritten || prev == null) 0L else prev) { line ->
                try {
                    messages.addAll(texts(line))
                } catch (e: Exception) {
                    onProblem("Transcript $transcript has a line that cannot be read, which is left out", e)
                }
            }
            Delta(path, transcript, prev, rewritten, end, messages)
        }
    } catch (_: NoSuchFileException) {
        null
    } catch (e: IOException) {
        onProblem("Cannot read transcript $transcript", e)
        null
    }

    private sealed interface ApplyOutcome {
        data class Applied(val changed: Boolean) : ApplyOutcome
        data class Retry(val currentDone: Long?) : ApplyOutcome
    }

    /**
     * Applies a pre-parsed [delta] inside an IMMEDIATE transaction. Re-checks the stored offset in case another IDE
     * indexed the file since [readDelta] ran; on a conflict returns [ApplyOutcome.Retry] so the caller can re-read
     * outside the write lock, falling back to an inline read only when [allowInlineRead] is set.
     */
    private fun applyDelta(c: Connection, delta: Delta, allowInlineRead: Boolean): ApplyOutcome {
        val currentDone = c.offsetOf(delta.path)
        val effective = if (currentDone == delta.expectedPrev) {
            delta
        } else {
            if (!delta.rewritten && currentDone == delta.end) return ApplyOutcome.Applied(false)
            if (!allowInlineRead) return ApplyOutcome.Retry(currentDone)
            readDelta(delta.path, delta.transcript, currentDone) ?: return ApplyOutcome.Applied(false)
        }
        if (effective.rewritten) c.forget(effective.path)
        if (effective.messages.isNotEmpty()) {
            c.prepareStatement("INSERT INTO msg(folded, text, file) VALUES (?, ?, ?)").use { insert ->
                for (text in effective.messages) {
                    insert.setString(1, foldStroke(text))
                    insert.setString(2, text)
                    insert.setString(3, effective.path)
                    insert.addBatch()
                }
                insert.executeBatch()
            }
        }
        c.prepareStatement("INSERT INTO progress(file, offset) VALUES (?, ?) ON CONFLICT(file) DO UPDATE SET offset = excluded.offset").use {
            it.setString(1, effective.path)
            it.setLong(2, effective.end)
            it.executeUpdate()
        }
        return ApplyOutcome.Applied(effective.messages.isNotEmpty() || effective.rewritten)
    }

    // Not DriverManager: it finds drivers through the system class loader, which does not see this plugin's jar.
    private fun <T> connect(block: (Connection) -> T): T = JDBC.createConnection("jdbc:sqlite:$file", CONFIG).use(block)

    /**
     * One explicit `BEGIN IMMEDIATE` write transaction on an open autocommit connection, so IDEs updating at once queue up.
     * Avoids `sqlite-jdbc`'s `setAutoCommit(false)`/`commit()`/`rollback()`, which immediately start a second phantom
     * `BEGIN IMMEDIATE` after every commit or rollback until `autoCommit = true`.
     */
    private fun <T> Connection.transaction(block: () -> T): T {
        execute("BEGIN IMMEDIATE")
        return try {
            block().also { execute("COMMIT") }
        } catch (e: Throwable) {
            try {
                execute("ROLLBACK")
            } catch (rb: Throwable) {
                e.addSuppressed(rb)
            }
            throw e
        }
    }

    companion object {
        /** Bumped whenever [texts] or the table changes. */
        private const val FORMAT = 2
        private const val BATCH_FILES = 32
        private const val MAX_CONFLICT_RETRIES = 3
        private val WHITESPACE = Regex("\\s+")
        private val COMBINING = Regex("\\p{M}+")

        private val CONFIG = SQLiteConfig().apply {
            // Another IDE may be writing; its transaction only runs fast batch inserts.
            setBusyTimeout(60_000)
        }.toProperties()

        private const val USER = "\"type\":\"user\""
        private const val ASSISTANT = "\"type\":\"assistant\""
        private const val SYNTHETIC = "<synthetic>"

        /** Folds Polish `ł`/`Ł` (which Unicode NFD does not decompose) to `l`/`L`, keeping character length 1:1. */
        private fun foldStroke(s: String): String =
            if ('ł' !in s && 'Ł' !in s) s else s.replace('ł', 'l').replace('Ł', 'L')

        /** Case-, accent- and stroke-folded form for matching short (< 3 char) query words. */
        private fun foldForMatch(s: String): String {
            val nfd = Normalizer.normalize(foldStroke(s), Normalizer.Form.NFD)
            return COMBINING.replace(nfd, "").lowercase(Locale.ROOT)
        }

        /** Restores original `ł`/`Ł` characters from [text] into the FTS5 [snippet] computed over `foldStroke(text)`. */
        private fun restoreStroke(text: String, snippet: String): String {
            if ('ł' !in text && 'Ł' !in text) return snippet
            val folded = foldStroke(text)
            val direct = folded.indexOf(snippet)
            if (direct >= 0) return text.substring(direct, direct + snippet.length)
            val lead = snippet.startsWith("…")
            val trail = snippet.endsWith("…")
            val core = snippet.removePrefix("…").removeSuffix("…")
            val pos = folded.indexOf(core)
            if (pos < 0) return snippet
            val original = text.substring(pos, pos + core.length)
            return buildString {
                if (lead) append('…')
                append(original)
                if (trail) append('…')
            }
        }

        /**
         * The messages a transcript [line] holds, as the conversation says them: what the human typed (or the skill they ran)
         * and the text blocks of the agent's reply, outside sidechains and `isMeta` lines, and not `claude`'s own error replies.
         */
        internal fun texts(line: String): List<String> {
            if (USER !in line && ASSISTANT !in line) return emptyList()
            val o = JsonParser.parseString(line).asJsonObject
            if (o["isSidechain"]?.asBoolean == true || o["isMeta"]?.asBoolean == true) return emptyList()
            return when (o["type"]?.asString) {
                "user" -> listOfNotNull(ClaudeSessionScanner.promptText(o))
                "assistant" -> assistantTexts(o)
                else -> emptyList()
            }
        }

        private fun assistantTexts(o: JsonObject): List<String> {
            val message = o.getAsJsonObject("message")
            if (message["model"]?.asString == SYNTHETIC) return emptyList()
            return message.getAsJsonArray("content").map { it.asJsonObject }
                .filter { it["type"].asString == "text" }.map { it["text"].asString }.filter { it.isNotBlank() }
        }

        private fun Connection.execute(sql: String) = createStatement().use { it.execute(sql) }

        private fun Connection.scalar(sql: String): Int = createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getInt(1) } }

        private fun Connection.pragmaString(sql: String): String = createStatement().use { s -> s.executeQuery(sql).use { if (it.next()) it.getString(1).orEmpty() else "" } }

        private fun Connection.progress(): Map<String, Long> = createStatement().use { s ->
            s.executeQuery("SELECT file, offset FROM progress").use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getLong(2)) } }
        }

        private fun Connection.offsetOf(path: String): Long? = prepareStatement("SELECT offset FROM progress WHERE file = ?").use { s ->
            s.setString(1, path)
            s.executeQuery().use { if (it.next()) it.getLong(1) else null }
        }

        private fun Connection.forget(path: String) {
            prepareStatement("DELETE FROM msg WHERE file = ?").use { it.setString(1, path); it.executeUpdate() }
            prepareStatement("DELETE FROM progress WHERE file = ?").use { it.setString(1, path); it.executeUpdate() }
        }
    }
}
