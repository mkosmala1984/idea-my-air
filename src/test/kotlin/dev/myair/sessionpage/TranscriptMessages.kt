package dev.myair.sessionpage

import dev.myair.sessioninput.SessionAppearance
import dev.myair.sessionview.SessionThread
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.pageMessage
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
            val json = pageMessage(ThreadChange.Reset(turns), true, pageLook(SessionAppearance(), true, 14)).toString()
            val written = System.nanoTime()
            out.resolve("%02d.json".format(i)).writeText(json)
            val sameTurns = turns.size - turns.distinctBy { it.id }.size
            val sameItems = turns.sumOf { t -> t.items.size - t.items.distinctBy { it.id }.size }
            println("MSG %02d: %d turns, %d items, %d problems, same ids: %d turns %d items, read %d ms, json %d ms %d kB".format(
                i, turns.size, turns.sumOf { it.items.size }, problems, sameTurns, sameItems, (read - began) / 1_000_000, (written - read) / 1_000_000, json.length / 1024))
        }
    }
}
