package dev.myair.sessionpage

import dev.myair.sessioninput.SessionAppearance
import dev.myair.sessionview.SessionThread
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.differences
import dev.myair.sessionview.linesOf
import dev.myair.sessionview.pageMessage
import dev.myair.sessionview.turnVersions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/**
 * Writes the messages the page would get for real transcripts, for `npm run drive:real`. It reads private files and tests
 * nothing, so it runs only on request: `MY_AIR_TRANSCRIPTS=<file with a transcript's path per line> MY_AIR_MESSAGES=<directory>`.
 */
@EnabledIfEnvironmentVariable(named = "MY_AIR_TRANSCRIPTS", matches = ".+")
class TranscriptMessages {
    @Test
    fun `writes what the page gets for each transcript`() {
        val out = Path.of(System.getenv("MY_AIR_MESSAGES")).createDirectories()
        Path.of(System.getenv("MY_AIR_TRANSCRIPTS")).readLines().filter { it.isNotBlank() }.forEachIndexed { i, file ->
            var problems = 0
            val began = System.nanoTime()
            val turns = SessionThread({ _, _ -> problems++ }).load(Path.of(file)).turns
            val read = System.nanoTime()
            val json = pageMessage(ThreadChange.Reset(turns), true, pageLook(SessionAppearance(), true, 14), Path.of(file).parent).toString()
            val written = System.nanoTime()
            out.resolve("%02d.json".format(i)).writeText(json)
            val sameTurns = turns.size - turns.distinctBy { it.id }.size
            val sameItems = turns.sumOf { t -> t.items.size - t.items.distinctBy { it.id }.size }
            println("MSG %02d: %d turns, %d items, %d problems, same ids: %d turns %d items, read %d ms, json %d ms %d kB".format(
                i, turns.size, turns.sumOf { it.items.size }, problems, sameTurns, sameItems, (read - began) / 1_000_000, (written - read) / 1_000_000, json.length / 1024))
        }
    }

    /**
     * How much of what the turns changed is known, and whether the lines counted from the patches alone are those of the two
     * contents, which come from other fields of the transcript.
     */
    @Test
    fun `compares the changed files of each transcript with their contents`() {
        val count = sortedMapOf<String, Int>()
        fun add(name: String) = count.merge(name, 1, Int::plus)
        for (file in Path.of(System.getenv("MY_AIR_TRANSCRIPTS")).readLines().filter { it.isNotBlank() }.map(Path::of)) {
            val thread = SessionThread({ _, _ -> })
            val turns = thread.load(file).turns
            for (turn in turns.filter { it.changes != null }) for (versions in turnVersions(turns, turn.id, thread.messagesOf(turn.id), listOf(file), file.parent.parent.parent.resolve("file-history"))) {
                add("files")
                add(versions.file.state.wire)
                if (versions.file.added == null) add("without lines")
                if (versions.mixed) add("changed by others in between")
                val before = versions.before
                val after = versions.after
                if (before == null || after == null) {
                    add(if (versions.parts == null) "nothing known" else "parts only")
                    continue
                }
                add("whole")
                if (versions.file.added == null || versions.mixed) continue
                val lines = differences(linesOf(before.text.orEmpty()), linesOf(after.text.orEmpty()))
                add(if (lines.sumOf { it.added } == versions.file.added && lines.sumOf { it.removed } == versions.file.removed) "same lines" else "other lines")
            }
        }
        println("CHANGES $count")
    }
}
