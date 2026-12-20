package dev.myair.store

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReviewProfilesTest {
    @Test
    fun `profiles parse and an unknown key throws`() {
        val ok = """{"profiles":[{"name":"deep","reviewers":[{"name":"a","prompt":"p","model":"opus","effort":"high"},{"name":"b","prompt":"q"}]}]}"""
        assertEquals(
            listOf(ReviewProfile("deep", listOf(Reviewer("a", "p", "opus", "high"), Reviewer("b", "q")))),
            parseReviewProfiles(ok),
        )
        assertThrows(IllegalStateException::class.java) { parseReviewProfiles(ok.replace("\"prompt\":\"q\"", "\"prompt\":\"q\",\"color\":1")) }
        assertThrows(IllegalArgumentException::class.java) { parseReviewProfiles(ok.replace("high", "huge")) }
        assertThrows(IllegalStateException::class.java) { parseReviewProfiles(ok.replace("\"name\":\"b\"", "\"name\":\"a\"")) }
    }

    @Test
    fun `a reviewer's profile is read`() {
        val text = """{"profiles":[{"name":"deep","reviewers":[{"name":"a","prompt":"p","profile":"work"}]}]}"""
        assertEquals("work", parseReviewProfiles(text).single().reviewers.single().profile)
    }

    @Test
    fun `a reviewer without profile is default`() {
        val text = """{"profiles":[{"name":"deep","reviewers":[{"name":"a","prompt":"p"}]}]}"""
        assertEquals(null, parseReviewProfiles(text).single().reviewers.single().profile)
    }

    @Test
    fun `a missing profiles file means no profiles`() {
        val dir = Files.createTempDirectory("profiles")
        val store = ReviewProfileStore(dir.resolve("review-profiles.json"))
        assertEquals(emptyList<ReviewProfile>(), store.read().getOrThrow())
        Files.writeString(store.file, "{}")
        assertTrue(store.read().isFailure)
    }

    @Test
    fun `write round-trips profiles and omits null optional fields`() {
        val dir = Files.createTempDirectory("profiles")
        val store = ReviewProfileStore(dir.resolve("review-profiles.json"))
        val profiles = listOf(
            ReviewProfile("shop", listOf(
                Reviewer("a", "Check <all> & 'things'", model = "opus", effort = "high", profile = "work"),
                Reviewer("b", "Simple check"),
            )),
            ReviewProfile("empty", emptyList()),
        )
        store.write(profiles)
        val raw = Files.readString(store.file)
        assertTrue(raw.contains("Check <all> & 'things'"))
        assertTrue(!raw.contains("\"model\": null"))
        assertEquals(profiles, store.read().getOrThrow())
    }

    @Test
    fun `parseReviewProfilesInput accepts both array and object wrapper`() {
        val expected = listOf(ReviewProfile("shop", listOf(Reviewer("a", "p", effort = "high"))))
        assertEquals(expected, parseReviewProfilesInput("""[{"name":"shop","reviewers":[{"name":"a","prompt":"p","effort":"high"}]}]"""))
        assertEquals(expected, parseReviewProfilesInput("""{"profiles":[{"name":"shop","reviewers":[{"name":"a","prompt":"p","effort":"high"}]}]}"""))
    }
}
