package dev.myair.editor

import dev.myair.claude.ReplyChunk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals

class ReplySectionsTest {
    private val utc = ZoneOffset.UTC

    @Test
    fun `empty chunks return no sections`() {
        assertEquals(emptyList(), replySections(emptyList(), utc))
    }

    @Test
    fun `merges consecutive chunks in the same second and omits repeated date on same day`() {
        val chunks = listOf(
            ReplyChunk("First line", Instant.parse("2026-12-05T10:01:12.100Z")),
            ReplyChunk("Same second", Instant.parse("2026-12-05T10:01:12.900Z")),
            ReplyChunk("Later same day", Instant.parse("2026-12-05T10:15:30Z")),
            ReplyChunk("Next day", Instant.parse("2026-12-06T08:00:05Z")),
            ReplyChunk("Later next day", Instant.parse("2026-12-06T09:30:00Z")),
        )

        assertEquals(
            listOf(
                ReplySection("2026-12-05 10:01:12", "First line\n\nSame second"),
                ReplySection("10:15:30", "Later same day"),
                ReplySection("2026-12-06 08:00:05", "Next day"),
                ReplySection("09:30:00", "Later next day"),
            ),
            replySections(chunks, utc),
        )
    }

    @Test
    fun `handles missing timestamps without failing`() {
        val chunks = listOf(
            ReplyChunk("No time 1", null),
            ReplyChunk("No time 2", null),
            ReplyChunk("Timed", Instant.parse("2026-12-05T12:00:00Z")),
        )

        assertEquals(
            listOf(
                ReplySection(null, "No time 1\n\nNo time 2"),
                ReplySection("2026-12-05 12:00:00", "Timed"),
            ),
            replySections(chunks, utc),
        )
    }
}
